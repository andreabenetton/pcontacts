// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.protoncontacts

import ezvcard.Ezvcard
import ezvcard.VCard
import ezvcard.VCardVersion
import ezvcard.parameter.AddressType
import ezvcard.parameter.EmailType
import ezvcard.parameter.ImageType
import ezvcard.parameter.TelephoneType
import ezvcard.property.Address
import ezvcard.property.Categories
import ezvcard.property.DateOrTimeProperty
import ezvcard.property.Email
import ezvcard.property.FormattedName
import ezvcard.property.Impp
import ezvcard.property.Key
import ezvcard.property.Nickname
import ezvcard.property.Note
import ezvcard.property.Organization
import ezvcard.property.Photo
import ezvcard.property.ProductId
import ezvcard.property.RawProperty
import ezvcard.property.StructuredName
import ezvcard.property.Telephone
import ezvcard.property.Title
import ezvcard.property.Uid
import ezvcard.property.Url
import ezvcard.property.VCardProperty
import java.net.URI
import java.net.URISyntaxException

/**
 * Applies a [ContactPatch] onto the contact's current cards (ADR-0017
 * §2, Choice 2C). Every property the app does not own stays where it
 * was, with its parameters and group; owned properties are edited in
 * place so their parameters survive too. Removing an email removes
 * its group-mates (`itemN.KEY`, `itemN.X-PM-*`) so no later property
 * inherits them; any other property is removed alone.
 *
 * Placement of new properties follows Proton's own client: `[V]`
 * WebClients `packages/shared/lib/contacts/constants.ts` keeps `FN`,
 * `UID`, `EMAIL` and the key fields in the SIGNED card and everything
 * else in the ENCRYPTED_AND_SIGNED card, with only `CATEGORIES` in the
 * CLEAR_TEXT card. A carrier that breaks those rules is rebuilt to them
 * before the patch: an `EMAIL` in an encrypted card (written by earlier
 * pcontacts versions) moves to the signed card, and a contact Proton
 * created by itself — auto-saved from a sent mail — arrives as one
 * CLEAR_TEXT card holding `FN`, `UID` and `EMAIL`, which `[A]` the
 * server refuses to take back in that card (Code 2001, seen live on
 * 2026-09-22): its `FN`, `UID`, `EMAIL` and key fields move to the signed
 * card and anything else to the encrypted one. `UID` is never minted
 * anew while a card carries one; a second one is dropped, as the merger
 * drops it on read.
 *
 * Key fields (`KEY`, `X-PM-*`) are taken over only from a card that
 * carries a signature. In a CLEAR_TEXT or unsigned ENCRYPTED card nobody
 * vouched for them and `[V]` Proton's client does not read them there
 * (WebClients `getPublicKeysVcardHelper.ts` at 680c96c takes pinned keys
 * from the SIGNED card alone); moving them into the signed card would
 * have the user's key vouch for a pinned key the user never saw. They
 * are left out of what is sent (review 2026-12-24, ADR-0017).
 */
internal class CardPatcher(carrier: List<DecryptedCard>, private val fallbackUid: String) {

    /** One card under edit; ENCRYPTED (unsigned) cards are re-emitted signed, never less. */
    class Card(val type: CardType, val vcard: VCard)

    val cards: MutableList<Card> = carrier.map { card ->
        val parsed = Ezvcard.parse(card.plaintext).first()
            ?: error("carrier card unparsable type=${card.originalType}")
        val unsigned = card.originalType == CardType.CLEAR_TEXT || card.originalType == CardType.ENCRYPTED
        if (unsigned) parsed.properties.filter { it.isKeyField() }.forEach { parsed.removeProperty(it) }
        val type = if (card.originalType == CardType.ENCRYPTED) CardType.ENCRYPTED_AND_SIGNED else card.originalType
        Card(type, parsed)
    }.toMutableList()

    // A card made here is vCard 4.0 like everything Proton's client writes; ez-vcard's
    // default is 3.0, which turns PREF=1 into TYPE=pref and which Proton refuses (Code 2001).
    private val signed: Card
        get() = cards.firstOrNull { it.type == CardType.SIGNED }
            ?: Card(CardType.SIGNED, VCard(VCardVersion.V4_0)).also { cards += it }

    private val encrypted: Card
        get() = cards.firstOrNull { it.type == CardType.ENCRYPTED_AND_SIGNED }
            ?: Card(CardType.ENCRYPTED_AND_SIGNED, VCard(VCardVersion.V4_0)).also { cards += it }

    init {
        normalise()
    }

    /**
     * Signed card owns `FN`, `UID`, the emails and the key fields; the
     * clear card owns nothing but `CATEGORIES`. Every EMAIL in the signed
     * card gets an `itemN` group when it has none — `[V]` Proton's client
     * always groups them and `[A]` the server refuses an ungrouped one
     * (Code 2001, seen live on 2026-09-22).
     */
    private fun normalise() {
        // The signed and encrypted cards may be created on the way; walk a snapshot.
        for (card in cards.toList()) {
            if (card.type == CardType.SIGNED) continue
            card.vcard.properties.filter { it.belongsToSignedCard() }.forEach { p ->
                card.vcard.removeProperty(p)
                val taken = (p is Uid && signed.vcard.uid != null) || (p is FormattedName && signed.vcard.formattedName != null)
                if (!taken) signed.vcard.addProperty(p)
            }
            if (card.type == CardType.CLEAR_TEXT) {
                card.vcard.properties.filter { it !is Categories && it !is ProductId }.forEach { p ->
                    card.vcard.removeProperty(p)
                    encrypted.vcard.addProperty(p)
                }
            }
        }
        signed.vcard.emails.filter { it.group.isNullOrBlank() }.forEach { it.group = freshGroup() }
        if (signed.vcard.uid?.value.isNullOrBlank()) signed.vcard.uid = Uid(fallbackUid)
    }

    /** `[V]` constants.ts SIGNED_FIELDS: fn, uid, email and the per-email key fields (`KEY`, `X-PM-*`). */
    private fun VCardProperty.belongsToSignedCard(): Boolean =
        this is FormattedName || this is Uid || this is Email || isKeyField()

    fun apply(patch: ContactPatch) {
        patch.fullName?.let { applyFullName(it.to) }
        patch.structuredName?.let { applyStructuredName(it.to) }
        applyEmails(patch.emails)
        applyPhones(patch.phones)
        applyAddresses(patch.addresses)
        applyIms(patch.imAccounts)
        patch.organization?.let { applyOrganization(it.to) }
        patch.notes?.let { applyNotes(it.to) }
        patch.photo?.let { applyPhoto(it.to) }
        patch.birthday?.let { change -> applyDate(change.to, { it.birthdays }, VCardDates::birthday) }
        patch.anniversary?.let { change -> applyDate(change.to, { it.anniversaries }, VCardDates::anniversary) }
        patch.nicknames?.let { applyNicknames(it.to) }
        patch.websites?.let { applyWebsites(it.to) }
    }

    /** The cards to upload: the signed card always, the others only while they still say something. */
    fun render(): List<Pair<CardType, String>> = cards
        .filter { it.type == CardType.SIGNED || it.vcard.properties.any { p -> p !is ProductId } }
        .map { card ->
            card.type to write(card.vcard, card.vcard.version ?: VCardVersion.V4_0)
        }

    // ---- scalars --------------------------------------------------------

    private fun applyFullName(value: String?) {
        val fn = value?.takeIf { it.isNotBlank() }
            ?: allEmails().firstOrNull()?.value
            ?: signed.vcard.formattedName?.value
            ?: "Unknown"
        val existing = cards.firstNotNullOfOrNull { it.vcard.formattedName }
        if (existing != null) existing.value = fn else signed.vcard.setFormattedName(FormattedName(fn))
    }

    private fun applyStructuredName(value: DecryptedStructuredName?) {
        val existing = cards.firstNotNullOfOrNull { it.vcard.structuredName }
        if (value == null) {
            existing?.let { n -> cards.forEach { it.vcard.removeProperty(n) } }
            return
        }
        val n = existing ?: StructuredName().also { encrypted.vcard.addProperty(it) }
        n.given = value.given
        n.family = value.family
        replaceHead(n.additionalNames, value.additionalNames)
        replaceHead(n.prefixes, value.prefixes)
        replaceHead(n.suffixes, value.suffixes)
    }

    /** The projection keeps only the first element of a list; edit that one and keep the tail. */
    private fun replaceHead(target: MutableList<String>, wanted: List<String>) {
        when {
            wanted.isEmpty() -> target.clear()
            target.isEmpty() -> target.addAll(wanted)
            else -> {
                target[0] = wanted[0]
                if (wanted.size > 1) {
                    target.subList(1, target.size).clear()
                    target.addAll(wanted.drop(1))
                }
            }
        }
    }

    private fun applyOrganization(value: DecryptedOrganization?) {
        val org = cards.firstNotNullOfOrNull { it.vcard.organization }
        val title = cards.firstNotNullOfOrNull { it.vcard.titles.firstOrNull() }
        if (value == null || (value.company == null && value.department == null)) {
            org?.let { o -> cards.forEach { it.vcard.removeProperty(o) } }
        } else {
            val o = org ?: Organization().also { encrypted.vcard.addProperty(it) }
            while (o.values.size < 2) o.values.add("")
            o.values[0] = value.company.orEmpty()
            o.values[1] = value.department.orEmpty()
            if (o.values.size == 2 && o.values[1].isEmpty()) o.values.removeAt(1)
        }
        val wantedTitle = value?.title?.takeIf { it.isNotBlank() }
        when {
            wantedTitle == null -> title?.let { t -> cards.forEach { it.vcard.removeProperty(t) } }
            title != null -> title.value = wantedTitle
            else -> encrypted.vcard.addTitle(Title(wantedTitle))
        }
    }

    private fun applyNotes(wanted: List<String>) {
        val existing = cards.flatMap { c -> c.vcard.notes.map { c to it } }
        existing.filter { (_, n) -> n.value !in wanted }.forEach { (c, n) -> c.vcard.removeProperty(n) }
        val present = existing.map { it.second.value }.toSet()
        wanted.filter { it !in present }.forEach { encrypted.vcard.addNote(Note(it)) }
    }

    /** At most one `BDAY` / `ANNIVERSARY` (`[V]` vcardProperties.ts); a new one takes the old one's card. */
    private fun <T : DateOrTimeProperty> applyDate(value: String?, present: (VCard) -> List<T>, build: (String) -> T) {
        val existing = cards.flatMap { c -> present(c.vcard).map { c to it } }
        existing.forEach { (c, p) -> c.vcard.removeProperty(p) }
        value?.let { (existing.firstOrNull()?.first ?: encrypted).vcard.addProperty(build(it)) }
    }

    /** A `NICKNAME` may hold several values; keep the wanted ones where they are, drop emptied properties. */
    private fun applyNicknames(wanted: List<String>) {
        val existing = cards.flatMap { c -> c.vcard.nicknames.map { c to it } }
        existing.forEach { (c, n) ->
            n.values.retainAll { it.trim() in wanted }
            if (n.values.isEmpty()) c.vcard.removeProperty(n)
        }
        val present = existing.flatMap { (_, n) -> n.values.map { it.trim() } }.toSet()
        wanted.filter { it !in present }.forEach { v ->
            encrypted.vcard.addNickname(Nickname().apply { values.add(v) })
        }
    }

    private fun applyWebsites(wanted: List<String>) {
        val existing = cards.flatMap { it.vcard.urls }
        existing.filter { it.value?.trim() !in wanted }.forEach(::remove)
        val present = existing.mapNotNull { it.value?.trim() }.toSet()
        wanted.filter { it !in present }.forEach { encrypted.vcard.addUrl(Url(it)) }
    }

    private fun applyPhoto(value: DecryptedPhoto?) {
        val inline = cards.flatMap { c -> c.vcard.photos.filter { it.data != null }.map { c to it } }
        if (value == null || value.data.isEmpty()) {
            inline.forEach { (c, p) -> c.vcard.removeProperty(p) }
            return
        }
        val type = value.mimeType?.let { ImageType.get(null, it, null) } ?: inline.firstOrNull()?.second?.contentType
        inline.forEach { (c, p) -> c.vcard.removeProperty(p) }
        (inline.firstOrNull()?.first ?: encrypted).vcard.addPhoto(Photo(value.data, type))
    }

    // ---- multi-valued ---------------------------------------------------

    private fun allEmails(): List<Email> = cards.flatMap { it.vcard.emails }

    private fun applyEmails(patch: ContactPatch.ListPatch<DecryptedEmail>) {
        patch.removed.forEach { e -> allEmails().filter { it.value == e.address }.forEach(::removeEmailWithGroup) }
        // Only the home/work tokens are Android's; any other type, the group and the keys stay (ADR-0023, 2026-10-15).
        fun setTypes(email: Email, e: DecryptedEmail) {
            email.types.removeAll { it.value.lowercase() in ANDROID_EMAIL_TOKENS }
            e.types.filter { it.lowercase() in ANDROID_EMAIL_TOKENS }.forEach { email.types.add(EmailType.get(it)) }
        }
        patch.modified.forEach { e ->
            allEmails().filter { it.value == e.address }.forEach {
                setTypes(it, e)
                it.pref = prefAfterEdit(it.pref, e.isPrimary)
            }
        }
        patch.added.forEach { e ->
            val email = Email(e.address)
            email.group = freshGroup()
            setTypes(email, e)
            if (e.isPrimary) email.pref = 1
            signed.vcard.addEmail(email)
        }
    }

    private fun applyPhones(patch: ContactPatch.ListPatch<DecryptedPhone>) {
        fun matches(t: Telephone, number: String) = (t.text ?: t.uri?.toString()) == number
        fun says(t: Telephone, p: DecryptedPhone) =
            ownTokens(t.types.map { it.value }, ANDROID_TEL_TOKENS) == ownTokens(p.types, ANDROID_TEL_TOKENS) &&
                (t.pref == 1) == p.isPrimary
        fun edit(t: Telephone, p: DecryptedPhone) {
            t.types.removeAll { it.value.lowercase() in ANDROID_TEL_TOKENS }
            p.types.forEach { token -> t.types.add(TelephoneType.get(token)) }
            t.pref = prefAfterEdit(t.pref, p.isPrimary)
        }
        fun add(p: DecryptedPhone) {
            val t = Telephone(p.number)
            p.types.forEach { token -> t.types.add(TelephoneType.get(token)) }
            if (p.isPrimary) t.pref = 1
            encrypted.vcard.addTelephoneNumber(t)
        }
        val all = { cards.flatMap { it.vcard.telephoneNumbers } }
        patch.removed.forEach { p -> all().filter { matches(it, p.number) }.forEach(::remove) }
        patch.modified.groupBy { it.number }.forEach { (number, wanted) ->
            replaceGroup(all().filter { matches(it, number) }, wanted, ::says, ::edit, ::add)
        }
        patch.added.forEach(::add)
    }

    private fun applyAddresses(patch: ContactPatch.ListPatch<DecryptedAddress>) {
        fun key(a: Address) = ContactPatch.addressKey(a.toDecrypted())
        fun says(addr: Address, a: DecryptedAddress) =
            ownTokens(addr.types.map { it.value }, ANDROID_ADR_TOKENS) == ownTokens(a.types, ANDROID_ADR_TOKENS) &&
                (addr.pref == 1) == a.isPrimary
        fun edit(addr: Address, a: DecryptedAddress) {
            addr.types.removeAll { it.value.lowercase() in ANDROID_ADR_TOKENS }
            a.types.forEach { token -> addr.types.add(AddressType.get(token)) }
            addr.pref = prefAfterEdit(addr.pref, a.isPrimary)
        }
        val all = { cards.flatMap { it.vcard.addresses } }
        patch.removed.forEach { a -> all().filter { key(it) == ContactPatch.addressKey(a) }.forEach(::remove) }
        patch.modified.groupBy(ContactPatch::addressKey).forEach { (k, wanted) ->
            replaceGroup(all().filter { key(it) == k }, wanted, ::says, ::edit, ::addAddress)
        }
        patch.added.forEach(::addAddress)
    }

    private fun addAddress(a: DecryptedAddress) {
        val addr = Address()
        addr.poBox = a.poBox
        addr.extendedAddress = a.extendedAddress
        addr.streetAddress = a.street
        addr.locality = a.locality
        addr.region = a.region
        addr.postalCode = a.postalCode
        addr.country = a.country
        a.types.forEach { token -> addr.types.add(AddressType.get(token)) }
        if (a.isPrimary) addr.pref = 1
        encrypted.vcard.addAddress(addr)
    }

    private fun applyIms(patch: ContactPatch.ListPatch<DecryptedIm>) {
        // By protocol, not by Proton's spelling of it: the phone keeps the protocol, so a removal
        // names `yahoo` where the card says `ymsgr`, and `xmpp` where it says `XMPP`.
        fun key(i: Impp) = "${i.uri?.schemeSpecificPart}|${canonicalImScheme(i.uri?.scheme)}"
        val all = { cards.flatMap { it.vcard.impps } }
        patch.removed.forEach { im ->
            val wanted = "${im.handle}|${canonicalImScheme(im.protocol)}"
            all().filter { key(it) == wanted }.forEach(::remove)
        }
        patch.added.forEach { im ->
            val scheme = im.protocol?.takeIf { it.isNotBlank() } ?: return@forEach
            imppOf(scheme, im.handle)?.let(encrypted.vcard::addImpp)
        }
    }

    // ---- helpers --------------------------------------------------------

    /**
     * A changed key's properties become [wanted] (ADR-0017, 2026-10-14): one already saying what
     * an entry says is left as it is, the rest are edited in place in order (parameters and group
     * survive), the surplus is removed with its group-mates and the shortfall added.
     */
    private fun <P : VCardProperty, T> replaceGroup(
        present: List<P>,
        wanted: List<T>,
        same: (P, T) -> Boolean,
        edit: (P, T) -> Unit,
        add: (T) -> Unit
    ) {
        val free = present.toMutableList()
        val rest = wanted.filterNot { w -> free.firstOrNull { same(it, w) }?.let(free::remove) == true }
        rest.forEachIndexed { i, w -> if (i < free.size) edit(free[i], w) else add(w) }
        free.drop(rest.size).forEach(::remove)
    }

    /**
     * An email goes with everything in its group: its key and send settings (`itemN.KEY`,
     * `itemN.X-PM-*`), as `[V]` WebClients `removeVCardProperty` removes them
     * (`packages/shared/lib/contacts/properties.ts` @ 444df12), for an email only.
     */
    private fun removeEmailWithGroup(email: Email) {
        val group = email.group
        for (card in cards) {
            card.vcard.removeProperty(email)
            if (group != null) {
                card.vcard.properties.filter { it.group == group }.forEach { card.vcard.removeProperty(it) }
            }
        }
    }

    /**
     * Any other property goes alone: a group only ties properties together for display, and a
     * phone removed with its whole group took a website, an address or, where an imported card
     * numbers its groups like the signed card does, an email and its key with it (review
     * 2026-11-18). The group's vendor labels (`itemN.X-ABLabel`) go once nothing is left in the
     * group for them to describe.
     */
    private fun remove(property: VCardProperty) {
        val group = property.group
        cards.forEach { it.vcard.removeProperty(property) }
        if (group == null) return
        val mates = cards.flatMap { card -> card.vcard.properties.filter { it.group == group }.map { card to it } }
        if (mates.all { (_, mate) -> mate is RawProperty }) {
            mates.forEach { (card, mate) -> card.vcard.removeProperty(mate) }
        }
    }

    private fun freshGroup(): String {
        val max = cards.flatMap { it.vcard.properties }
            .mapNotNull { it.group }
            .mapNotNull { GROUP_PATTERN.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }
            .maxOrNull() ?: 0
        return "item${max + 1}"
    }

    private fun Address.toDecrypted() = DecryptedAddress(
        poBox = poBox?.takeIf { it.isNotBlank() },
        extendedAddress = extendedAddress?.takeIf { it.isNotBlank() },
        street = streetAddress?.takeIf { it.isNotBlank() },
        locality = locality?.takeIf { it.isNotBlank() },
        region = region?.takeIf { it.isNotBlank() },
        postalCode = postalCode?.takeIf { it.isNotBlank() },
        country = country?.takeIf { it.isNotBlank() }
    )

    private companion object {
        /** The TEL TYPE tokens Android can express; any other token on the property is not ours to touch. */
        val ANDROID_TEL_TOKENS = setOf("home", "work", "cell", "mobile", "fax", "pager", "main")
        val ANDROID_ADR_TOKENS = setOf("home", "work")
        val ANDROID_EMAIL_TOKENS = setOf("home", "work")
        val GROUP_PATTERN = Regex("item(\\d+)", RegexOption.IGNORE_CASE)

        /** The TYPE tokens of [own] among [tokens], as a set: a subset test would let OTHER's `[]` match anything. */
        fun ownTokens(tokens: List<String>, own: Set<String>): Set<String> =
            tokens.map { it.lowercase() }.filter { it in own }.toSet()
    }
}

/**
 * The IMPP of [handle] under [scheme]. Characters a URI does not take (a space, `#`, `%`) are
 * escaped and read back as they were; null when [scheme] is no URI scheme, as a custom label can
 * be. `URI(String)` threw a checked `URISyntaxException` for either, which nothing caught, so the
 * change of such a contact never left the phone (review 2026-12-24).
 */
internal fun imppOf(scheme: String, handle: String): Impp? = try {
    Impp(URI(scheme, handle, null))
} catch (_: URISyntaxException) {
    null
}

/**
 * One name per IM protocol, in lower case, as a phone row gives it back (`ImProtocolMapper` in
 * `:core:contacts-writer` reads these aliases as one protocol). A custom scheme is only
 * lower-cased.
 */
internal fun canonicalImScheme(scheme: String?): String? = when (val lower = scheme?.lowercase()) {
    "jabber" -> "xmpp"
    "msnim" -> "msn"
    "ymsgr" -> "yahoo"
    "gtalk" -> "googletalk"
    else -> lower
}

/** A pinned key or a sending preference of an email address. */
private fun VCardProperty.isKeyField(): Boolean =
    this is Key || (this is RawProperty && propertyName.startsWith("X-PM-", ignoreCase = true))

/**
 * A parameter value holding a quote or a line break can only be written caret-encoded
 * (RFC 6868), and that is how it arrived: the reader decoded it. Without the second attempt
 * the write threw and the contact could never be updated again (review 2026-12-24). Every
 * card that wrote before is written exactly as before. [U] that Proton's clients decode
 * carets; the card held them when it came from Proton.
 */
private fun write(vcard: VCard, version: VCardVersion): String {
    fun text(caret: Boolean) =
        Ezvcard.write(vcard).version(version).versionStrict(false).prodId(false).caretEncoding(caret).go().trimEnd()
    return try {
        text(caret = false)
    } catch (_: IllegalArgumentException) {
        text(caret = true)
    }
}

/**
 * PREF=1 is the phone's primary flag. Any other value is Proton's order among the rest, which
 * the phone neither shows nor changes: it stays through an edit (review 2026-12-24).
 */
private fun prefAfterEdit(current: Int?, isPrimary: Boolean): Int? = if (isPrimary) 1 else current?.takeIf { it != 1 }
