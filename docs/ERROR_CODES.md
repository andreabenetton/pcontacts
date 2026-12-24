<!--
  SPDX-License-Identifier: GPL-3.0-only
  SPDX-FileCopyrightText: 2026 pcontacts contributors
-->

# Error codes

When Proton refuses a change made on the phone, pcontacts stops sending it
and lists it as failed. In the app: **Sync** card → **N changes failed
permanently** → **Tap to review**. Each failed change shows two lines:

- a sentence in your language saying what Proton refused and what to do;
- below it, the code as Proton sent it, for example
  `HTTP 422, Proton code 2050`. Quote this line when you report a problem.

**Retry** sends the contact as it is on the phone now, so correct it first
when the sentence asks you to. **Discard** drops the change; the next sync
puts Proton's version back on the phone.

Proton does not document its codes for third-party apps. The names below
come from the source of Proton's web client (`[V]`); what each means for a
contact comes from what Proton answered a test account (`[A]`, with the
date). Proton's own app checks a contact before saving it, so its users
never meet most of these.

Two kinds of refusal show in the code line:

- **HTTP 422**: Proton refused a value in the contact, such as an invalid
  email address or a name that is too long. You can correct it on the
  phone.
- **HTTP 400**: Proton refused how pcontacts built the contact (its vCard
  cards: which fields go in which card, signatures, version). Nothing in
  the contact needs correcting; pcontacts needs a fix, so report it.

## Codes on a failed change

| Proton code | What the app says | What to do |
|---|---|---|
| 2050 `[V]` `[A]` 2026-10-15 | Proton found an email address in this contact invalid ("Email address failed validation"). | Correct the address on the phone, then tap Retry. |
| 2059 `[V]` | Proton did not accept the domain of an email address (the part after @). | Correct the domain on the phone, then tap Retry. |
| 2052 `[V]` | Proton found a website address in this contact invalid. | Correct the website on the phone, then tap Retry. |
| 2024 `[A]` 2026-10-15 | A detail is too long for Proton ("Input string too long"). A contact's name can have at most 190 characters; pcontacts now shortens a longer one before sending (below), so this code means some other detail. | Shorten it on the phone, then tap Retry. |
| 2001, 2002, 2011, 13060 `[A]` 2026-10-15; 2060 `[V]` | Proton did not accept the way pcontacts wrote this contact. Seen for: a signature that does not match its card (2001), a vCard version other than 4.0 (2001), an email without its group (2001), a field such as a phone number in the signed card (2001), a missing name or identifier (2002), an unknown card type (2011), two signed cards (13060). 2060 is "PGP format": Proton refused the encryption or signature of a card. Versions up to 2.5.1 encrypted cards to one key too many on accounts with RSA keys, the likely cause of [#71](https://github.com/andreabenetton/pcontacts/issues/71), changed in 2.5.2. | Report it (below). Retry sends the same cards and fails again, except after an update that fixes the cause: a 2060 from before 2.5.2 goes through with Retry. |
| 2061 `[V]`, 2501 `[A]` 2026-10-01 | Proton no longer has this contact. It was deleted on Proton, for example on the web. | Tap Discard. |
| 2026 `[V]` | Proton does not allow this change on your account. | Check the account on Proton's web app; otherwise Discard. |
| any other code | Proton refused this change without saying why. | Tap Retry. If it fails again, report it (below). |

The `[V]` names are those in Proton's web client,
`packages/shared/lib/errors.ts` in
[ProtonMail/WebClients](https://github.com/ProtonMail/WebClients). Its name
for 2011, "not allowed", does not fit what a contact update answered with it
(an unknown card type), so the app goes by the live answer. 2060 is not in
the web client; it is `PgpFormat` in Proton's Rust clients,
`project/mail/rust/api/mail-api-session/src/consts.rs` in
[ProtonMail/clients](https://github.com/ProtonMail/clients).

## Values adjusted before sending

Proton's own app checks a contact before saving it. pcontacts applies the
same rules before it sends one, and fixes what it can instead of letting
Proton refuse the change. Each fix is listed on the **Sync** card as
**values adjusted for Proton** until you tap **Dismiss**:

| Rule in Proton's app `[V]` | What pcontacts does |
|---|---|
| A name has at most 190 characters | Shortens it to 190 |
| A first or last name has at most 94 characters | Shortens it to 94 |
| An email address has no spaces around it | Removes the spaces |

Only values that differ from Proton's copy are adjusted. Proton keeps the
adjusted value, and the phone gets it with the next sync. An email address
that is still invalid after the spaces are removed is sent as it is: if
Proton refuses it (code 2050), it is listed as a failed change.

## Failed changes without a Proton code

| Shown below the sentence | What the app says | What to do |
|---|---|---|
| `HTTP 400` (or another status) with no code | Proton refused this change without saying why. | Tap Retry. If it fails again, report it. |
| `HttpException: …` | The same. A change that failed before version 2.0 kept this form. | Tap Retry, or Discard. |
| `contact not found locally` | This contact is no longer on this phone. | Tap Discard. |
| `network error` | Proton could not be reached. | Tap Retry once the phone is online. |
| `group needs an email` | Proton groups need an email address, and this contact has none. | Tap Discard; see [contact groups](FAQ.md#how-do-contact-groups-sync-and-what-are-the-limits). |
| anything else | Something went wrong on this phone. | Tap Retry. If it fails again, report it. |

## Sign-in errors

The sign-in screen shows these under the form:

| What the app says | What it means | What to do |
|---|---|---|
| Sign-in failed. Wrong username or password? | Proton's code 8002 `[V]`: the password does not match the account. | Check the username and the password; in two-password mode, this is the login password. |
| Proton refused the sign-in (HTTP …, code …). This does not mean the password is wrong. | Proton refused for another reason, for example too many attempts (HTTP 429) or an address it distrusts. The brackets hold Proton's HTTP status and code, or the kind of error when Proton sent neither. | Wait a few minutes and try again, without a VPN if you use one. If it keeps happening, report the line in brackets (below). |
| Could not reach Proton. Check your connection and try again. | No answer from Proton. | Check the connection, then try again. |
| Your account still uses an old sign-in format that pcontacts does not support. | Proton reports the account on sign-in version 0 to 2 `[V]`; pcontacts supports 3 and 4. | Sign in once at proton.me, which updates the account, then try again. |
| Signed in, but your account's keys use an old format that pcontacts does not accept. | The account's key has no salt `[V]`. | Sign in once at proton.me, which updates the keys, then try again. |
| Signed in, but this password does not open your account's encryption keys. | The password signed in but does not unlock the keys. | Sign in once at proton.me, then try again. |
| Proton has blocked sign-in attempts for now (HTTP …, code …). | Proton's code 2028: sign-in for the account or the address is blocked for a while. | Do not retry; wait, and check that you can still sign in at proton.me. |
| Proton asks for a verification that pcontacts cannot show yet (…). | Proton wants more than the captcha (a code sent to the recovery address, or approval from another device); known on accounts with Proton Sentinel ([#112](https://github.com/andreabenetton/pcontacts/issues/112)). | Do not keep retrying: repeated attempts may get the sign-in blocked. Report the line in brackets. |
| This app version is no longer accepted by Proton. Please update pcontacts. | Proton refused the app's version, or the first request of the sign-in (HTTP 400 or 422). | Update pcontacts; if it is up to date, report the "Details:" line. |
| The password was accepted, but the next step failed (…). | The sign-in went through, but fetching or opening the account's keys failed. | Try once more; if it repeats, report the line in brackets instead of retrying many times. |
| Couldn't verify Proton's identity. Your connection may be intercepted; sign-in was stopped. | The signature on Proton's sign-in parameters did not verify against the key pinned in the app. | Try on another network. Do not sign in on one where this repeats. |
| Server proof mismatch. Your connection may be intercepted. | The server did not prove that it knows the password. | As above. |
| Internal SRP error. Try again or report this. | The sign-in computation failed on the phone. | Try again; report it if it repeats. |
| Sign-in failed. Please try again. | Anything else, including an answer from Proton that could not be read or a failure to store the session on the phone. | Try again; report it if it repeats. |

Up to version 2.5.0, every refusal of the sign-in read "Wrong username or
password?" ([#81](https://github.com/andreabenetton/pcontacts/issues/81)).

## Codes the app handles on its own

These never appear as a failed change:

- **9001** `[V]`: Proton asks for a captcha. A notification, **Proton
  verification required**, opens it (or explains what to do when Proton
  sent no page).
- **12087** `[V]`: a captcha answer was too old. The app drops it and asks
  again when Proton does.
- **5003, 5004** `[V]`: Proton no longer accepts this version of the app.
  The notification **pcontacts needs an update** appears; only an update
  helps.
- **2500** `[A]` 2026-10-14: a contact with the same identifier is already
  on Proton. The app links the phone contact to the one on Proton instead of
  creating a second copy.
- **HTTP 429 and 5xx**, and network errors: Proton is busy or unreachable.
  The change stays queued and is sent again later, waiting longer each time
  (at most an hour).

## Sign-out errors

If a sign-out could not finish, Settings shows "Sign-out reported errors:"
followed by one or more of these:

| Code | What it means | What to do |
|---|---|---|
| `sync_still_running` | A running sync had not stopped after 10 seconds. Nothing was removed. | Tap **Sign out** again. |
| `secretstore_wipe_failed` | The session keys could not be removed from the phone. The account is kept so the sign-out can be repeated. | Tap **Sign out** again; report it if it repeats. |
| `contacts_delete_failed` | The Proton account's contacts could not be removed from the phone. The rest of the sign-out went on. | Android removes them with the account; if any remain, report it. |
| `room_clear_failed` | The app's sync records could not be cleared. | Report it; clearing the app's storage in Android's settings removes them. |
| `account_remove_failed` | The account entry could not be removed from Android's accounts. Its secrets are already gone. | Remove the account in Android's Settings → Accounts. |
| `no_account` | There was no account to sign out. | Nothing. |

## Reporting a code

Open an issue at
[github.com/andreabenetton/pcontacts/issues](https://github.com/andreabenetton/pcontacts/issues)
with:

- the line below the sentence, for example `HTTP 400, Proton code 2060`
  (for a sign-in, what the message shows in brackets or on its
  "Details:" line; to take a screenshot of it, first turn on **Allow
  screenshots** in the ⋮ menu of the sign-in screen);
- the app version (under the app name in pcontacts);
- what kind of change it was: a new contact, an edit, a deletion, and which
  kind of detail changed (a phone number, a photo, a birthday).

Do not paste the contact's name, numbers or addresses: the code and the
kind of change are enough.
