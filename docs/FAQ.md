<!--
  SPDX-License-Identifier: GPL-3.0-only
  SPDX-FileCopyrightText: 2026 pcontacts contributors
-->

# FAQ

Practical questions from real devices. Each answer says what happens, why,
and what to do. Where a maintainer can verify the claim on a phone, the
check is given at the end of the answer.

## A contact I saved from WhatsApp disappeared after signing out, or after the 2.0 update

The contact was never in the Proton account. WhatsApp's own "save contact"
screen offers a storage called "Phone" ("Telefono" on an Italian phone).
That is not Android's device storage and not any account your phone knows:
WhatsApp writes the row under an account of type `PHONE` that no app
registers with Android. Android's real device storage is the account with
no name and no type on AOSP and GrapheneOS, or the one the maker configures
(`vnd.sec.contact.phone` on Samsung); a bare `PHONE` is neither. Android's
contacts provider treats rows of an unregistered account as leftovers and
deletes them, without a trace, the next time the list of accounts on the
phone changes. Signing out of
pcontacts removes the Proton account and is such a change; adding or
removing a Google account or any other account would do the same. The
automatic sign-out of the 2.0 update triggered it too.

So this is WhatsApp's bug, twice over: its save screen ignores Android's
default account for new contacts, and the storage it preselects is an
account Android does not know, which makes the row disposable. pcontacts
only ever deletes rows of its own account. It cannot protect a row it does
not own from the provider's cleanup; its sign-out is merely the trigger,
as any account change would be.

What to do:

- Move it with pcontacts: in *Import details from linked contacts*, open the
  contact and tap **Move to Proton**. The contact itself moves into the
  Proton account — star, ringtone and links included — and the next sync
  creates it on Proton. The dialog names other dates, relations and SIP
  addresses, which Proton would not keep; phonetic names and custom labels
  are not kept either. **Create** copies the details instead and leaves
  the original alone (ADR-0026).
- Or move the contact yourself before it is lost: open it in
  the Contacts app (Google Contacts, Fossify Contacts, ...) and use "Move to
  another account", choosing the Proton account. pcontacts pushes it at the
  next sync and confirms the create.
- For new contacts, set the Proton account as the default for new contacts
  where the phone allows it (see below) and save from the Contacts app. WhatsApp's own picker ignores
  that default; if it lists the Proton account, choose it there.

Maintainer check: `adb shell content query --uri content://com.android.contacts/raw_contacts --projection _id:account_type:account_name:sourceid:dirty --where "display_name LIKE '%Name%'"`.
A row with `account_type=PHONE` and no `sourceid` is the doomed one. A
probe row with that account type on a test phone vanishes the moment an
account is removed.

## WhatsApp shows a phone number instead of the name

WhatsApp shows a name only when the number matches a contact in the phone's
address book. When the contact that held that number is gone (see the
previous question), or the Proton contact holds a different number than the
one WhatsApp knows, WhatsApp falls back to the number. Check which numbers
the Proton contact carries; two people with the same surname are easy to
mix up.

## The Contacts app shows two or three entries for one person

Every messenger keeps its own read-only mirror row per matched contact:
"WhatsApp", "Telegram", "Signal". Apps like Fossify Contacts permit to list
those sources separately; Google Contacts folds them under one name. The mirrors
follow the real contact and disappear with it. The real contact is the row
under the Proton account, or under "Telefono"/"Phone" if it was saved the
way described above.

## My device contacts show Proton details after the first sync

The device contacts were not changed. pcontacts adds a separate Proton
account and writes only to the contacts of that account. What changed is
the display: when a device contact and a Proton contact have the same
name, the Contacts app shows them as one. A filter such as "Device" only
decides which contacts are listed; an opened contact shows the details of
all its sources together, so the Proton details appear next to the device
ones, and twice when both copies hold the same number or email (reported
on GrapheneOS,
[issue #104](https://github.com/andreabenetton/pcontacts/issues/104)).

To see the two copies:

- Android's own Contacts app (AOSP, GrapheneOS): open the contact, then
  the ⋮ menu → "View linked contacts". It lists one entry per account.
  "Unlink" there separates them and deletes nothing.
- Fossify Contacts: the contact sources are listed at the bottom of the
  contact. Fossify merges contacts of the same name on its own; with
  Settings → "Merge duplicate contacts" off, the copies are separate
  entries, each with only its own details. ⋮ → "Filter" chooses which
  sources are listed.

However they are displayed, the copies stay separate contacts:

- Only the contacts of the Proton account are synced. A device contact is
  never sent to Proton, even when it is shown merged with a Proton one.
- Sign-out removes the contacts of the Proton account from the phone and
  leaves the device contacts as they were (see "What does sign-out
  delete, and what does it keep?" below).
- A device contact, or single details of it, reaches Proton only when you
  import it yourself: *Import details from linked contacts* lists the
  contacts other accounts hold, you open one, select the details and
  confirm with **Import**, or **Create** when the contact is not in Proton
  yet. The device contact stays as it is (ADR-0023). Nothing is imported
  by default or in the background.

Maintainer check: `adb shell content query --uri content://com.android.contacts/raw_contacts --projection _id:contact_id:account_type:account_name --where "display_name LIKE '%Name%'"`.
Two rows with the same `contact_id`, one with `account_type=io.pcontacts.account`
and one of the device storage, are such a linked pair.

## How do I make new contacts go to Proton?

The main screen has "Default account for new contacts". On Android 15 and
later it opens Android's "Contacts storage" page; on older Android the
button says so. The same setting inside Android's own Contacts app (AOSP,
CalyxOS, GrapheneOS) opens that page too.

The page offers "Device only" and the accounts the system counts as
eligible. Since Android 16 QPR1 that is a list of account types fixed by
the maker of the system, and no app can add itself to it:

- **GrapheneOS** removed the list. Every account on the phone can be
  chosen, the Proton account included.
- **CalyxOS** lists Google and DAVx5 accounts only, so the Proton account
  cannot be chosen there (reported in
  [issue #97](https://github.com/andreabenetton/pcontacts/issues/97);
  CalyxOS tracks the limit in its own
  [issue 3464](https://gitlab.com/CalyxOS/calyxos/-/work_items/3464)).
- **Plain AOSP** ships an empty list: the page offers "Device only" and
  nothing else.

On CalyxOS and plain AOSP the Proton account can still be made the default
from a computer, with the adb steps
[below](#calyxos-and-plain-aosp-setting-the-default-over-adb).

Without them, the choice is made in the Contacts app each time you create
a contact. Android's own Contacts app (AOSP, CalyxOS,
GrapheneOS) has "Saving to" at the top of the new-contact screen. Samsung
Contacts has a "Save contact to" list there, where the account appears as
"PContacts" (pcontacts 2.2.1 and earlier were missing from that list).
Fossify Contacts has it under "Source", at the bottom of its editor, and
preselects the account chosen last time.

A contact saved in the Proton account is pushed at the next sync. Apps
that write contacts themselves, WhatsApp included, may still pick their
own storage.

### CalyxOS and plain AOSP: setting the default over adb

Android accepts the choice over adb even when the page does not list the
account. A user confirmed it on CalyxOS 8.0.5.21 (Android 17): afterwards
the "Contacts storage" page shows the Proton account as the default and
new contacts are saved to it. Plain AOSP has the same code but nobody has
reported trying it there yet. pcontacts cannot do this for you: the
permission it needs is reserved to the system's own Contacts app and to
apps whose signing key the maker of the system listed. It is optional, and
only worth trying if you are comfortable undoing it.

1. See the current setting and note the number printed for
   `key_default_account_state`: 1 means no default, 2 device storage, 3 an
   account. That number is what step 4 puts back.

   `adb shell content call --uri content://com.android.contacts --method queryDefaultAccountForNewContacts`
2. Find the account name. It is the name printed next to
   `type=io.pcontacts.account`.

   `adb shell dumpsys account | grep io.pcontacts.account`
3. Make the Proton account the default, with NAME replaced by the name from
   step 2.

   `adb shell content call --uri content://com.android.contacts --method setDefaultAccountForNewContacts --extra key_default_account_state:i:3 --extra account_name:s:NAME --extra account_type:s:io.pcontacts.account`
4. To undo, put back the number from step 1 (shown here for 1; use `i:2`
   if step 1 printed 2).

   `adb shell content call --uri content://com.android.contacts --method setDefaultAccountForNewContacts --extra key_default_account_state:i:1`

While it is set, an app that saves a contact without choosing an account
puts it in the Proton account, so it is uploaded at the next sync, and
newer apps may no longer be able to save to device or SIM storage. Signing
out of pcontacts resets the default; repeat step 3 after signing back in.

## What does sign-out delete, and what does it keep?

Sign-out revokes the session on Proton, deletes every contact row of the
Proton account from the phone, wipes the app's bookkeeping and secrets, and
removes the Android account. It leaves the rows of every other account
alone, apart from the provider cleanup described in the first question.

Removing the Proton Contacts account in Android's Settings → Accounts
does the same: the session is ended and the app's bookkeeping and secrets
are wiped. Sign-out also works with the Contacts permission revoked;
Android removes the account's contacts when the account goes.

Local edits in the Proton account that were not sent yet are lost with the
rows. The sync card shows pending and failed changes before you sign out;
run "Sync now" and let the card reach "Up to date" first. Signing out
while a sync is running stops that sync first; what it had not sent yet
is lost the same way.

## Why did 2.0 ask me to sign in again and download everything?

The secret store changed format. The app signs the old account out on
its first start (or at the first background sync, with a notification),
and a fresh sign-in downloads all contacts again. Contacts already on
Proton come back unchanged. Local edits that had not been sent are lost,
as with any sign-out.

## I turned on two-password mode (or changed my password) and pcontacts asks me to sign in again

Turning Proton's **two-password mode** on or off, changing your password,
or signing out of all devices on proton.me ends every session, the one
pcontacts uses included. The next sync stops and pcontacts shows **Sign
in required**: sign out in the app and sign in again. In two-password
mode, sign-in asks for your second password after the login password (and
after the 2FA code), as Proton's own apps do.

Expect a full resync: signing out removes the Proton contacts from the
phone and the new sign-in downloads all of them again. Contacts already
on Proton come back unchanged; local edits that had not been sent yet are
lost, as with any sign-out — let a sync finish before changing these
settings.

## I cannot take a screenshot of the sign-in screen

The screens where the password, the second password and the 2FA code are
typed are kept out of screenshots, screen recordings, casts and the
recent-apps preview. To capture a sign-in error for a report, open the ⋮
menu on that screen and turn on **Allow screenshots**. It applies at once
and stays as set, through a sign-out too, until you turn it off.

## When does pcontacts show a notification?

One trigger each:

- **Sign in required**: a sync finds the session unusable, or the 2.0
  update needs the one-time sign-in.
- **Verification required**: Proton demands a captcha (code 9001).
- **pcontacts needs an update**: Proton no longer accepts this version of
  the app; only an update helps.
- **Contact sync failed**: a sync failed and no sync has completed for a
  day (or for two sync intervals, if that is longer). Shown once; the next
  completed sync removes it.
- **Deletions wait for your confirmation**: a background sync found more
  than 10 contacts deleted on the phone and due on Proton at once. Nothing
  is deleted on Proton until you choose **Delete on Proton** or **Keep
  all** on the sync card.
- **Contacts with problems**: a background sync left failed, quarantined
  or conflicted contacts; posted once per change of the count, removed by a
  clean run. A sync started from the app stays silent because the card is
  on screen.
- **Dependency vulnerability**: once per app version, when the shipped
  audit snapshot has an open CVE.
- **New advisories**: only with the opt-in osv.dev check on, once per new
  advisory.

## A change failed and shows a code. What does it mean?

When Proton refuses a change, the **Sync** card lists it under **changes
failed permanently**; tap it to see each one. The first line says in plain
words what Proton refused and what to do, the line below is Proton's code
(for example `HTTP 422, Proton code 2050`). [Error codes](ERROR_CODES.md)
lists every code, what it means, and when to tap Retry or Discard. A code
Proton does not explain asks to retry first; if it fails again, report it
with that line, as the same page describes. A name that is too long, or an
email address with spaces around it, is not refused: pcontacts fits it to
Proton's rules before sending and lists it as **values adjusted for
Proton**; the same page explains each adjustment.

## I deleted a contact on a Samsung and pcontacts asks what to do

Samsung Contacts moves a deleted contact into its Recycle bin, where no
sync app can see it. pcontacts cannot tell that apart from a contact
another app removed, so it asks instead of guessing: "Delete from
Proton" removes it on Proton too (after the usual one-hour grace, which
you can cancel), "Put it back" restores it on the phone. Restoring it
from the Recycle bin yourself also settles the question. With the
Recycle bin switched off in Samsung Contacts settings (called "Trash" on
some versions), nothing is asked: a deletion reaches Proton as on any other
phone, after the usual grace hour. Switching it off permanently deletes
whatever the bin holds; Samsung asks first.

## The sync interval slider has an "Off" position. What does it do?

"Off" turns Android's Contacts sync off for the Proton account, exactly as
the switch under Settings, Accounts. Any interval turns it back on. A
switch flipped in Android Settings shows as "Off" in the app. When the
phone-wide "Auto-sync data" switch is off, the sync card says so and links
to the system page: nothing syncs on its own then, only "Sync now" works.

## How can I see where a contact is stored?

Fossify Contacts shows the source under each entry. Google Contacts shows
the account below the name when a contact is opened. The Proton account
appears under the email address or username you signed in with.

## "Send via Proton Mail" shows another app's icon, or asks which app to open

Another installed app claims to open every file and link, so Android
offers both it and pcontacts for that row. OpenDocument Reader does this
when its "Offer to open any file" setting is on. Android's own Contacts
app then shows the icon of whichever app it lists first, and a tap asks
"Open with". The other app cannot read the contact: the Contacts app does
not give it access.

Tap the row once, choose pcontacts and then **Always**. From then on the
row goes straight to Proton Mail, and the Contacts app shows pcontacts'
icon. Turning the other app's catch-all setting off works too.

## How do contact groups sync, and what are the limits?

Proton and Android keep groups in different places, and pcontacts translates
between the two:

- **Proton puts email addresses in a group, Android puts whole contacts.** On
  Proton, each address of a contact can be in a group or not (the web app asks
  which addresses to add when a contact has several). On the phone, a contact
  is either in a group or not.
- **Adding a contact to a group on the phone adds all of its email
  addresses** to the Proton group. **Removing it removes all of them**, also
  any that were added on Proton one by one.
- **An address added to a contact later is not added to its groups.** Add it
  to the group on Proton's web app, or remove the contact from the group on
  the phone, sync, and add it again.
- **A contact without an email address cannot be in a Proton group.** If you
  put one in a group on the phone, the sync card lists the change as failed:
  "Proton groups need an email address". Tap **Discard**, and the next sync
  puts Proton's groups back on the phone. Any other change made in the same
  edit (a new phone number, a removed address) still reaches Proton.
- **Groups themselves are managed on Proton's web app.** A group created on
  the phone ("Create new…" under Label in Android's Contacts app, or a new
  group in Samsung Contacts) stays on the phone: it is not sent to Proton,
  and its members are dropped the next time the contact is updated from
  Proton. Renaming or deleting a Proton group on the phone is not sent to
  Proton either: the next sync puts Proton's name back, and a deleted
  group comes back with all its members. A group renamed on Proton is
  renamed on the phone.
- **Contact groups need a paid Proton plan.** On a free plan Proton has no
  contact groups, and there is nothing to sync.

Changes go to Proton at the next sync, and changes made on Proton come back
the same way. A contact changed on both sides keeps both: pcontacts sends
only what you changed on the phone, so a group added on the web meanwhile
stays. In Android's own Contacts app, groups are called **labels** and appear
under **More fields** when editing a contact.

