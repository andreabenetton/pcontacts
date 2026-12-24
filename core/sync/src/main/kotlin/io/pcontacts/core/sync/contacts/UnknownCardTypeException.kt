// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.core.sync.contacts

/**
 * Proton's copy of a contact holds a card whose wire `Type` this build does not know ([types]).
 * `[V]` Proton's client defines four (`CONTACT_CARD_TYPE`, see `CardType`); a fifth can only come
 * from a newer Proton. `[U]` what an update does to a card it leaves out is not known, so the
 * update is not sent: nothing this build cannot read is overwritten (ADR-0029, rule 6).
 */
internal class UnknownCardTypeException(val types: List<Int>) : Exception("unknown card type")
