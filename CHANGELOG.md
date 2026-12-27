<!--
  SPDX-License-Identifier: GPL-3.0-only
  SPDX-FileCopyrightText: 2026 pcontacts contributors
-->

# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [2.8.1] - 2026-12-27

### Fixed

- **A large batch of deletions could be sent without your confirmation.**
  More than 10 deletions at once wait until you confirm them, but the app
  counted them again at every sync: after you kept one contact of a batch
  of 11, or when "Keep all" was interrupted after its first contact, the
  remaining ten no longer counted as a batch and were deleted on Proton.
  And "Delete on Proton" also released deletions you had not been shown:
  ones still in their one-hour wait, or made a moment before the tap. A
  held deletion now stays held until you decide about it, and a
  confirmation covers exactly the deletions listed when you gave it.
- **A contact you chose to keep could still be deleted on Proton.** After
  "Keep Proton's version" for a contact deleted on the phone, "Keep" on a
  pending deletion or "Discard" on a failed one, the app recorded the
  choice and then restored the contact on the phone. If the app was
  stopped between the two steps, or the phone's contacts could not be
  reached, the deleted entry stayed, the next sync queued its deletion
  again, and an hour later the contact was deleted on Proton. The contact
  is now restored first, and the choice is recorded only once that
  worked; otherwise the entry stays in Settings to be answered again.
- **"Allow screenshots" applies while its menu is still open.** After the
  box was ticked on the sign-in screen, captures stayed blocked until the
  menu closed: the menu is a window of its own and kept the protection it
  opened with. It now follows the tick at once.
- **A revoked session or a refused app version is noticed in two more
  places.** While a sync loaded the account's address keys, and while it
  renewed its session token, either answer was taken for an ordinary
  failure and the sync went on. It now ends at once and asks for the
  sign-in or the update, as the rest of the sync does since 2.8.0.
- **A contact with content this version cannot read is not deleted on
  Proton unasked.** When Proton's copy holds a card of a type the app
  does not know, an edit was already refused, but a deletion made on the
  phone compared only what the app can read and could go through. It is
  now held, and the app asks, as it does when the copy cannot be compared
  at all.
- **A contact created on the phone and deleted before its first sync
  completed is not deleted on Proton if it was edited there.** When the
  create reached Proton but its confirmation was lost, deleting the
  contact on the phone removed Proton's copy at once, even one another
  device had edited meanwhile. That copy is now removed only while Proton
  shows it untouched since it was created; otherwise it is kept, and the
  next sync brings it back to the phone.

## [2.8.0] - 2026-12-24

### Security

- **A key opens only with the key password, and only as itself.** A
  private key that was not protected by a passphrase opened with any
  password, and the protected part of the user's own key opened under
  another key's public half. Proton is not known to send such keys; a
  server that did could have had a key of its own trusted as the user's,
  for checking signatures and for encrypting what pcontacts sends. Both
  are now refused, as Proton's own apps refuse them (ADR-0020).
- **An encryption key nobody signed is never signed along with an edit.**
  Proton's copy of a contact can hold a part that carries no signature.
  When a signed contact held such a part, an edit on the phone moved what
  it said into the signed parts and signed it with your key, including a
  pinned encryption key for an email address. Keys and sending
  preferences found in an unsigned part are no longer sent back. A
  signed contact with such a part is listed as not verified, and an edit
  of it asks first, as it does after a failed signature check (ADR-0017).
- **A large batch of deletions is no longer sent to Proton unasked.**
  Contacts deleted on the phone are deleted on Proton an hour later, where
  it cannot be undone. That applied to any number of them, with no
  notification: a contacts app that cleans up, or a mistaken "select
  all", could empty the Proton address book. More than 10 deletions at
  once now wait: a notification says so, and the sync card offers "Delete
  on Proton" or "Keep all". Ten or fewer go as before (ADR-0017).
- **Removing the account in Android's settings now signs out.** Removing
  the Proton Contacts account from Android's account settings, not with
  "Sign out" in the app, removed the contacts and nothing else: the session
  stayed valid on Proton, and the session keys and sync records stayed on
  the phone. They are now wiped and the session is ended, as "Sign out"
  does; the sign-in screen checks again before a new sign-in (ADR-0004).
- **Each stored secret opens only in its own place.** The session tokens
  and the key password are each sealed on the phone under the device
  key, but nothing tied a sealed value to its entry: one copied over
  another entry of the file would have opened there. Each is now sealed
  under its name. Values stored by 2.7.0 and earlier are read once and
  sealed again; nobody has to sign in again (ADR-0009).
- **Redirects are not followed.** A redirect from Proton's servers to a
  numeric address would have been followed without the check that keeps
  requests on `proton.me`. Any redirect now fails the request.
- **Signing out leaves no session tokens behind.** A sync that renewed
  its session at the moment of signing out could store the new tokens
  after the wipe. Renewed tokens are now stored only while their session
  is still the one signed in.
- **A sign-in that is left unfinished leaves nothing behind.** Pressing
  Back while the last step of a sign-in ran, or just after it, could
  leave the session and the sealed key password on the phone with no
  account using them. Both cases are now wiped.
- **The session id is no longer copied into Android's account
  database.** It was written there unencrypted and never read; the copy
  is removed when the app starts.
- **Signing out also removes the notes about adjusted contacts and the
  cookies of Proton's verification page.** Both stayed on the phone
  after a sign-out. The cookies now go as soon as the verification
  screen closes.
- **Sign out works without Contacts access.** With the Contacts
  permission revoked, "Sign out" was refused, so the session stayed
  valid and its keys stayed on the phone. It now signs out; Android
  removes the account's contacts when the account goes.
- **The sign-in screen is not captured unless you allow it.** The
  screens where the password, the second password and the 2FA code are
  typed are kept out of screenshots, screen recordings, casts and the
  recent-apps preview. To capture a sign-in error for a report, open
  the ⋮ menu on that screen and turn on **Allow screenshots**; it
  applies at once and stays as set until you turn it off.
- **Only the app's own notification can open the verification page.**
  Another app could start pcontacts with extras that opened Proton's
  verification page or its fallback dialog. The request is now tied to
  a random value the sync stores when it posts the notification, and
  is honoured once.
- **Switching the advisory check off stops a check that is running.**
  A check started with "Check now" carried on after the switch went
  off, and put its result and a notification back. It now stops before
  its next request and keeps nothing (ADR-0025).
- **A contact photo cannot exhaust memory.** A photo from Proton was
  decoded at whatever size its header declared, so a small crafted
  file could ask for a bitmap of gigabytes and end the sync. Photos
  are now decoded at no more than 2048 px, and one that still does not
  fit is skipped.
- **A sync can no longer leave records behind for an account that was
  removed.** When the account was removed in Android's settings while
  a sync ran, pcontacts waited three seconds and wiped its data
  whether or not the sync had ended; what the sync wrote afterwards
  stayed for the next sign-in. The sync is now cancelled, what it
  would still record is refused, and the wipe runs again once the
  sync has ended; a sign-in waits for that (ADR-0029, ADR-0004).
- **The log no longer names your account.** The lines written at the
  start of a sync carried the account's email address, one line
  carried Proton's contact ids, and the key-unlock lines carried
  Proton's key ids. They now carry a short tag in their place, and
  anything shaped like an email address is removed from every log
  line. Logs pasted into an issue no longer say whose they are
  (ADR-0015).

### Fixed

- **"Sign out" is available while a sync is running.** The button was
  greyed out whenever a sync was in progress or about to start, so a sync
  that kept failing and being retried by Android kept the user from
  signing out for a while. Signing out now stops a running sync first and
  removes the account's data only once that sync has really ended (#121).
- **Losing a thousand contacts or more at once no longer stops sync on
  Android 11 and older.** When that many contacts had been removed on
  Proton since the last sync, pcontacts told its database to forget them
  in one step, which the database of those Android versions refuses. That
  sync failed, and so did every sync after it. The step is now done in
  parts. The lists of unverified and unsigned contacts had the same
  limit and came up empty beyond it; they are read in parts too.
- **A sign-out interrupted by a screen rotation no longer leaves the
  account half signed out.** Rotating the phone, or anything else that
  rebuilt the screen during "Sign out", stopped the sign-out where it
  was: the account could stay with sync switched off for good, or stay
  listed with its session already wiped. A sign-out that has begun now
  finishes.
- **"Add account" in Android's settings no longer signs you out.** With
  pcontacts signed in, adding a second Proton Contacts account there
  opened the sign-in form; going back from it wiped the session of the
  account in use, and finishing it as someone else mixed the two accounts'
  data. pcontacts handles one account: the form no longer opens while one
  is signed in, and a short message says to sign out first.
- **Deleting a contact group on the phone no longer removes its members
  from the group on Proton.** The phone's Contacts app deletes a group
  together with its memberships, and each member edited afterwards was
  then taken out of the group on Proton too, while the group itself never
  came back on the phone. Groups are still managed on Proton: the next sync
  now brings the deleted group back with all its members and removes
  nobody on Proton.
- **A group renamed on Proton is renamed on the phone.** Only new groups
  got their name; a rename on Proton, or a group renamed on the phone, kept
  the old one.
- **"Use phone version" no longer replaces Proton's photo with the
  phone's copy.** Android keeps a reduced copy of a contact photo.
  Choosing the phone version in a conflict about anything else sent that
  copy over Proton's original, or removed the original when the photo
  had never reached the phone. Proton's photo now stays unless the photo
  was changed or removed on the phone.
- **An instant-messaging address with a space no longer blocks the
  contact's changes.** A handle with a space, `#` or `%`, or a service
  with a custom name, made the upload of every change to that contact
  fail. Such a handle is now sent escaped and reads back as it was; an
  address whose service name cannot be written is left out and the rest
  of the change goes through.
- A failure of the phone's key store during a request no longer closes
  the app; the request fails and the sync reports it.
- Warnings from the network layer and the secret store (a revoked
  session, a Proton error code, a stored secret that no longer opens) are
  now written to the system log, redacted like every other record. They
  were written nowhere.
- An instant-messaging account that Proton stores under another name for
  its protocol (`ymsgr` for Yahoo, `XMPP` in capitals) can be deleted on
  the phone; it used to come back on the next sync.
- pcontacts no longer takes over a contact's default number, email or
  address. Each time a contact changed on Proton, its row was written as
  the default again, replacing a default chosen on another account's copy
  of that person. The default is now left to you; Proton's own "preferred"
  mark is still kept on the Proton row.
- The first phone number and address of a contact are no longer marked
  as preferred on Proton by an unrelated edit made on the phone.
- A sign-in answer from Proton that cannot be decoded, or a failure to
  store the session on the phone, shows "Sign-in failed" where it used to
  close the app.
- **One unreadable address key no longer stops the sync.** An address
  key whose token signature could not be parsed ended the whole run;
  that key is now skipped like any other key that fails its check.
- **A sync that keeps failing is now reported.** The "Contact sync
  failed" notification depended on a signal that was never raised, so
  it never appeared. It now shows once when no sync has completed for
  a day (or two sync intervals, if that is longer) and goes away with
  the next completed sync.
- **Bulk import says how many contacts it really moves.** The "will be
  moved into Proton" note counted only the rows on screen, so selected
  contacts hidden by a filter or a search were moved without being
  counted.
- **Settling a conflict cannot be left half done.** Choosing a version
  for a conflicting contact took several separate database writes; if
  the app was stopped between them, a contact deleted on Proton could
  lose its mapping with nothing queued. The writes are now one
  transaction.
- **An edit changed back right after it was sent is no longer lost.**
  If a contact was edited, sent, and then put back as it was before
  the next download recorded it, the second change was not noticed and
  the download restored the first one. The app now remembers what it
  sent.
- **A contact whose card holds a quoted parameter can be updated
  again.** A parameter value with a quote or a line break (written
  with RFC 6868 carets by some exporters) could be read but not
  written back, so every change to that contact failed for good.
- **Editing an email, phone or address keeps Proton's ordering.** A
  change to one entry removed its `PREF=2…n`, the order Proton keeps
  among the non-primary entries.
- **A sync stopped at the wrong moment can no longer delete a contact
  that was changed on Proton.** When a contact deleted on the phone had
  been edited on Proton, pcontacts held the deletion back and asked. It
  noted Proton's new state before it recorded the question; if Android
  stopped the app between the two, the next sync saw nothing to ask
  about and deleted the contact. Both are now written together
  (ADR-0029).
- **A deletion pcontacts cannot check no longer goes through unasked.**
  Before a contact deleted on the phone is deleted from Proton,
  pcontacts compares Proton's copy with what it saw at the last sync.
  When it had nothing to compare with (the saved state missing or
  unreadable, or Proton's copy unreadable) it deleted anyway. It now
  holds the deletion and asks in Settings: delete it anyway, or keep
  Proton's version and put it back on the phone (ADR-0029, ADR-0017).
- **A revoked session or a refused app version now stops the sync at
  once.** When Proton ended the session (signed out everywhere, a
  password change) or refused the app's version in the middle of a
  sync, each contact was counted as its own failure: every queued
  change got a retry delay, every download was skipped, and the sync
  ended as if it had run. It now stops at the first such answer and
  asks for the sign-in or the update (ADR-0029).
- **A Contacts app that does not answer is no longer read as an empty
  address book.** When Android's contacts storage answered a query
  with nothing at all, pcontacts took it for "no contacts", "no
  changes" or "in no group", and could go on to rewrite contacts,
  remake groups or mark changes as failed. A sync now stops there and
  is retried, and the import list shows nothing rather than offer a
  move it could not check (ADR-0029, ADR-0022).
- **A contact holding something this version cannot read is not
  overwritten.** If Proton ever stores part of a contact in a card
  type pcontacts does not know, an edit made on the phone would have
  sent the contact back without that part. Such an edit is now held
  among the failed changes, with the reason, until a version that
  reads the type sends it. No such type is in use today (ADR-0029,
  ADR-0017).
- **An edit that only moves punctuation between fields is now
  noticed.** pcontacts tells a changed contact from an unchanged one
  by a fingerprint of its fields, and the fingerprint could not tell
  the nicknames "a,b" from "a" and "b", or a semicolon moved from a
  street into a city. Such an edit was not synced. The fingerprint
  now keeps every value apart. The first sync after the update
  fetches every contact once to renew it, and rewrites none that did
  not change (ADR-0008).
- **"Move to Proton" loses only what its warning named.** If a
  contact gained an event, a relation or a SIP address between the
  preview and your confirmation, the move went ahead and lost it
  without having said so. The move now stops and shows the preview
  again (ADR-0026).
- **A sign-out is written to the log.** What a sign-out did, and what
  failed in it, went to a logger that wrote nowhere, both for "Sign
  out" in the app and for an account removed in Android's settings. A
  sign-out that fails can now be diagnosed from the log.

### Internal

- **Three build checks the project relied on now exist.** The rule against
  logging outside the logging module was enforced in the app module only;
  it now covers every module, the cryptography and API modules included. A
  rule against opening a preferences file outside the storage module, and
  a check that no source file names Proton's server-side export endpoint,
  had been described in the project's rules but never written; both run on
  every push. Two modules' unit tests were missing from the CI run and
  have been added.
- **The release job no longer leaves its token on disk.** The checkout
  of the tag-triggered release workflow kept the job's write-capable
  token in `.git/config` for the whole Gradle build, readable by every
  build script and dependency. It is not persisted any more.
- **The `androidx.sqlite` blanket suppression is gone.** It matched the
  whole group and was labelled a false positive, a leftover of the NVD
  scan's CPE matching; with osv.dev it would have shown any future,
  genuine advisory for those artifacts as green. No advisory is listed
  for them today, so the audit snapshot is unchanged.
- **The last advisory suppression is gone too.** The entry for the
  debug-only inspector of WorkManager 2.11.2 was pinned in a way the
  audit never read, so it marked that CVE as assessed on any dependency
  at any version; WorkManager has been 2.12.0 since October and has no
  advisory listed. The file now holds no entry.

## [2.7.0] - 2026-12-24

### Changed

- **Sign-in works the way Proton's current apps do.** pcontacts now opens
  a session with Proton before it sends the username, and identifies as a
  current Proton client instead of an old one. Proton no longer lists the
  pcontacts session as outdated, which had kept the post-quantum
  encryption opt-in unavailable while pcontacts was signed in. Nobody has
  to sign in again: a session from an earlier version is listed as current
  after its next sync. Signing in on an account that already uses
  post-quantum keys is still not tested; see the known limitations (#112,
  ADR-0028).

### Fixed

- **A refused sign-in no longer reads "Could not reach Proton".** When
  Proton refused the app's client version, or answered the first sign-in
  request with an error, the sign-in screen blamed the connection. It now
  shows what Proton answered: the HTTP status, Proton's code and the
  endpoint. A real connection failure names its cause on a "Details" line.
  A block by Proton at that first request is shown as a block, where it
  used to ask for an update of pcontacts (#112).

## [2.6.2] - 2026-12-23

### Fixed

- **A sign-in that Proton stops part-way now says why.** On an account
  with Proton Sentinel, Proton asks for a verification pcontacts cannot
  show (a code sent to the recovery address or phone, or approval from
  another device). The sign-in form used to reset without a word, or say
  only "Sign-in failed". It now names the verification Proton asked for,
  and a step refused after the password was accepted shows Proton's HTTP
  status, code and endpoint, so it can be reported. A sign-in that finds
  no usable key on the account says that as well. When Proton asks for
  such a verification, signing in is still not possible; see the known
  limitations (#112).
- **A block by Proton is no longer answered with "try again in a few
  minutes".** When Proton blocks sign-in attempts (code 2028), the message
  now says so and asks to wait instead of retrying.

### Changed

- **Post-quantum keys are covered by tests.** Unlocking one of Proton's
  opt-in post-quantum keys and reading, verifying, encrypting and signing
  contact cards with it is now tested against keys and cards made by
  Proton's own OpenPGP library, on the JVM and on Android. Nothing in the
  app had to change for it. An account that opted in has not been tested
  yet; see the known limitations (#112).
- **Dependencies updated:** Compose BOM 2026.12.00, androidx.core 1.20.0,
  jackson-core 2.23.1; the build moves to Kotlin 2.5.0, Android Gradle
  Plugin 9.5.3, Gradle 9.9.4 and KSP 2.3.16. Building from source now
  needs the Android SDK 37.1 platform, which the build downloads itself.

## [2.6.1] - 2026-11-18

### Security

- **An encrypted card is read to its end before it is trusted.** A card
  in the newer AEAD encryption format that was altered or cut short after
  the part pcontacts reads was accepted as sound. The whole message is now
  read and checked first. Proton's apps are not known to send that format
  today.
- **The key a contact is encrypted to follows the dates on the key's
  signatures, as Proton's apps do.** A key signature that had lapsed could
  hide an older one still in force, leaving "no encryption key"; a
  signature or a key dated in the future was accepted early. The newest
  signature in force now decides, and future-dated ones wait.

### Fixed

- **An edit made while a sync runs no longer disappears with a contact
  deleted on Proton.** When a contact was deleted on Proton and edited on
  the phone during the same sync, the contact was removed with the edit in
  it. It is now kept and listed as a conflict, as an edit made before the
  sync already was. The same holds for a duplicate copy being cleaned up.
- **A photo removed right after a sync wrote it is no longer kept on
  Proton unasked.** The removal looked like no change and Proton's photo
  stayed. The contact is now listed as a conflict: **Use phone version**
  removes the photo on Proton, **Use Proton version** puts it back.
  This also covers a removal made on 2.6.0 just before updating.
- **Removing a phone number, address, website or chat handle no longer
  removes other fields with it.** Some contacts, mostly imported ones, tie
  several fields into one group. Removing one of them on the phone removed
  the whole group on Proton, in some cases an email address and its
  encryption key. Only the removed field goes now; removing an email
  address still removes its key and send settings, as in Proton's apps.
- **One contact too large for the phone no longer stops the download.** A
  contact Android refused to store failed the sync for every contact after
  it, on every run. It is now skipped and counted as failed, and the
  others are written.

## [2.6.0] - 2026-11-17

### Security

- **A contact is encrypted only to a key whose signatures check out.** The
  key a card is encrypted to was chosen from flags that were read, not
  verified, and a ring with no suitable key fell back to its primary key.
  Every signature that decides it must now verify against the account's
  primary key, and a change that has no key to encrypt to fails, listed
  as "no encryption key", instead of using another key.
- **A damaged or altered encrypted card is refused.** Decryption returned
  the card without checking its integrity, and accepted a card with no
  integrity protection at all. Both are refused now, as Proton's apps
  refuse them.
- **An edit on the phone no longer vouches for a contact whose signature
  failed.** Every change signs all of the contact's cards again with your
  key, so an edit to one field signed whatever Proton held, including a
  card whose signature had failed. Such a change now waits in the
  conflicts list: **Use phone version** signs and sends it, **Use Proton
  version** drops it.

### Added

- **Accounts whose keys an organization manages can sign in and sync.**
  Their user keys open with a token the organization key decrypts, as in
  Proton's web app. Not yet tried with a real organization account.

### Fixed

- **Contacts without a signature are no longer counted as verified.**
  Some contacts, such as imported or automatically saved ones, carry no
  signature at all. They were counted as verified; they now have their
  own neutral line on the Sync card, apart from contacts whose signature
  failed. After the update every contact is fetched once more to record
  this; nothing is rewritten on the phone.
- **A photo changed while a change was being sent is no longer lost.**
  The new photo was recorded as already synced and was replaced by the
  one sent before it.
- **An edit made while a sync writes to the phone is no longer
  overwritten.** A contact edited between the sync's check and its write
  was replaced by Proton's copy; an edit made while the sync cleared its
  "changed" mark could be forgotten. Both are kept and sent now.
- **Contacts with large photos no longer stop the download.** Many
  contacts with photos were written in one batch too large for Android,
  and the same batch failed on every sync.
- **A contact deleted before it reached Proton is removed for good.** When
  a contact was deleted on the phone before pcontacts had sent it to
  Proton, for example one whose creation Proton had refused, its deleted
  row stayed behind and was checked again on every sync. It is now removed.
  A refused creation of such a contact is dropped with it, instead of
  staying among the failed changes.

### Changed

- **Dependencies updated:** OkHttp 5.5.1, BouncyCastle 1.87,
  kotlinx-serialization 1.13.0, jsoup 1.24.1, jackson-core 2.23.0; the
  build moves to Android Gradle Plugin 9.5.1, Gradle 9.9.1 and KSP 2.3.13.

## [2.5.2] - 2026-11-16

### Fixed

- **Contacts on accounts with RSA keys are encrypted the way Proton's
  apps encrypt them.** Older Proton accounts have RSA keys; newer ones
  have ECC keys. On an RSA account pcontacts encrypted each contact card
  to the account's signing key as well as its encryption key. Proton's
  own apps name code 2060 "PGP format", and this is the likely cause of
  the changes Proton refused with it
  ([#71](https://github.com/andreabenetton/pcontacts/issues/71)). A card
  is now encrypted to the one key flagged for encryption. After the
  update, tap **Retry** on changes that failed with code 2060. Such a
  refusal now reads as a pcontacts problem to report, not an unexplained
  one.
- **Signing in no longer flashes the empty sign-in form** after the 2FA
  code or the second password is accepted; the screen stays on the step
  that finished until the app opens.
- **An edit made on a duplicate of a synced contact is no longer lost.**
  When another app left two copies of one Proton contact on the phone,
  an edit to the second copy was read from the first, and the second was
  then removed as a duplicate. The edited copy now becomes the contact:
  its change goes to Proton and the untouched copy is the one removed.

## [2.5.1] - 2026-10-31

### Changed

- **The build moves to Android Gradle Plugin 9.5, Gradle 9.8 and Android
  SDK 37.** Nothing changes in the app; building it from source needs the
  SDK 37 platform, which the build downloads itself.

### Fixed

- **Sign-in says why Proton refused it.** Every refusal of the sign-in
  used to read "Wrong username or password?", so a blocked attempt, too
  many attempts or a lost connection looked like a wrong password
  ([#81](https://github.com/andreabenetton/pcontacts/issues/81)). Only
  Proton's wrong-password answer says so now. A lost connection says
  Proton could not be reached, and any other refusal shows Proton's HTTP
  status and code, for example "Proton refused the sign-in (HTTP 422,
  code 2028)", to quote in a report. An account still on one of Proton's
  oldest sign-in formats is asked to sign in once at proton.me, which
  updates it, instead of failing as a wrong password.
- **A refusal Proton reports inside a successful answer no longer closes
  the app.** Proton sometimes answers HTTP 200 with an error code. Since
  2.0.0 such an answer could crash pcontacts in the middle of a sync or a
  sign-in. It is now handled like any other refusal: a change Proton
  refused this way is listed as failed with its code, and a sync it stops
  is not reported as a connection problem.

## [2.5.0] - 2026-10-15

### Changed

- **A contact is fitted to Proton's rules before it is sent.** Proton's
  own app does not save a name over 190 characters, a first or last name
  over 94, or an email address with spaces around it. pcontacts now
  shortens such a name and removes the spaces before sending, instead of
  having the change refused, and lists each adjustment on the Sync card
  ("values adjusted for Proton") until you dismiss it. Proton keeps the
  adjusted value and the phone gets it with the next sync. An email
  address that is still invalid is sent as it is and, if Proton refuses
  it, listed as a failed change as before.
- **Email types sync both ways.** An email marked home or work keeps its
  type on the phone and on Proton; before, every email on the phone was
  "other" and a type set on either side was lost. The Contacts app now
  offers home, work and other for a Proton contact's email. After the
  update every contact is rewritten once from Proton; a home or work type
  you had set on the phone is sent to Proton first, and a different type
  on each side is shown as a conflict for you to settle.

- **The build checks dependencies against osv.dev only.** CI's
  vulnerability check asks osv.dev about every artifact the app ships and
  fails on any open HIGH or CRITICAL advisory, as the OWASP
  Dependency-Check scan did at CVSS 7.0, which it replaces. It needs no
  key, so Dependabot's pull requests are checked like any other. Kotlin
  is updated to 2.4.21.

### Fixed

- **A failed change names its cause correctly**
  ([#71](https://github.com/andreabenetton/pcontacts/issues/71)). Codes
  2001 and 2011 meant a contact Proton cannot take in the form pcontacts
  wrote it, not an invalid detail or a change the account does not allow:
  the app now says so and asks to report it, since correcting the contact
  cannot help. A detail Proton finds too long (code 2024) now says to
  shorten it. Each meaning was checked against Proton on a test account;
  [docs/ERROR_CODES.md](docs/ERROR_CODES.md) lists them.

## [2.4.2] - 2026-10-15

### Changed

- **Photos go to Proton the way Proton's own app sends them**
  ([#71](https://github.com/andreabenetton/pcontacts/issues/71)): fitted
  to 180 × 180 pixels and saved as JPEG, with their type. The photo on
  the phone is not changed, and a photo already on Proton is not sent
  again. This is a first step on changes Proton refuses with code 2060,
  whose cause is not confirmed yet.
- **Plain words for a change Proton refuses.** In Settings, a failed
  change now says what Proton refused, when Proton's code tells it: an
  invalid email address, the domain of an email address, an invalid
  website address, an invalid detail, a contact Proton no longer has, or
  a change not allowed on the account. Where the cause is fixable it says
  to correct it on the phone and tap Retry. A code Proton does not
  explain, such as 2060, says so and asks to retry, then to report it.
  Proton's code stays shown below; [docs/ERROR_CODES.md](docs/ERROR_CODES.md)
  lists every code and what to do.

## [2.4.0] - 2026-10-15

### Fixed

- **A removal survives an interrupted sync.** If a sync was cut off just
  after Proton accepted an edit, a phone number or other detail removed on
  the phone afterwards could come back. The app now recognises an edit
  Proton already accepted.
- **No second copy on the phone when Proton's answer to a new contact is
  lost.** The download could add the contact Proton had just stored as a
  second row next to the phone's own.
- **A contact is removed from the phone only when Proton confirms it is
  gone.** A contact missing from Proton's list was deleted on the phone
  straight away; a list that left one out by mistake would have removed
  it. The app now asks Proton about that contact first.
- **An edit made while a sync runs is kept.** A contact changed on the
  phone while a sync was downloading could be overwritten by the copy
  from Proton. Such contacts are now left for the next sync, which merges
  the change.
- **An edit is no longer lost after a download was cut short.** If a
  sync stopped right after writing a contact to the phone, an edit made
  to it before the next sync was overwritten from Proton. The app now
  asks which version to keep.
- **A contact deleted right after it was created no longer comes back.**
  If a sync was cut off just after Proton stored a new contact, and the
  contact was then deleted on the phone, the next sync brought it back
  from Proton. The deletion now removes the copy Proton holds.
- **No stuck "failed change" after keeping the phone's version of a
  contact deleted on Proton.** An edit made on the phone right after that
  choice was queued under the deleted contact's id and failed on every
  sync until discarded; it now goes with the contact's new copy.
- **The card no longer stays on "Sync in progress" after a sync ended**
  ([#70](https://github.com/andreabenetton/pcontacts/issues/70)). Android
  can keep reporting a sync as pending when none is left to run; the card
  then said "Sync in progress…" with "Sync now" greyed out until the phone
  restarted. A pending sync now counts only for a short while after the
  app asked for one; a running sync still shows as before.
- **A contact created on the phone is never sent to Proton twice.** If
  the sync was stopped, or the connection dropped, right after Proton
  stored a new contact but before the phone recorded it, the next sync
  sent it again, which could leave a duplicate on Proton or remove the
  phone's own copy. Each new contact now carries an identifier of its
  own, and a contact Proton already holds is recorded instead of sent
  again. A stopped sync also finishes recording a contact Proton has
  confirmed.
- **An edit right after creating a contact is no longer lost.** A
  contact created on the phone was only linked to its Proton copy at the
  next download, so an edit made before then was set aside and then
  overwritten. The link is now made as soon as Proton confirms the
  contact.
- **A phone number or address held twice is no longer flattened.** A
  number saved twice with different labels (say *home* and *work*), or
  added on the phone and on Proton with different labels, kept only one
  of them, and an edit to one copy could be dropped or written over
  Proton's label without a word. Each number, address and email is now
  merged with all its copies: identical changes go through, different
  changes on both sides ask you which version to keep, and a copy's
  other details (such as a custom label) stay as they were.
- **A rate-limited sync waits at most 30 seconds per retry.** When Proton
  asked the app to slow down, the wait it named was taken as given,
  however long, and a wait given as a date was ignored. Both forms are
  now understood and each wait is capped at 30 seconds.

## [2.3.1] - 2026-10-14

### Fixed

- **Large accounts finish their first sync**
  ([#70](https://github.com/andreabenetton/pcontacts/issues/70)). Contacts
  were fetched one at a time and recorded only once all of them were
  written, so on an account with about 1000 contacts the sync ran longer
  than Android lets a background sync run, was stopped, and started over
  every time: the card stayed on "Sync in progress" with a stale count.
  Contacts are now fetched a few at a time and written and recorded in
  chunks of 50, so a stopped sync keeps its progress and the next one
  carries on. The log notes each chunk with its timings.
- **A sync Android stops is no longer counted as a failure.** Android
  stops a background sync that runs too long or is replaced by a newer one;
  that stop used to be recorded as a sync error or a network error. It is
  now logged as a stop, and the next sync carries on.

## [2.3.0] - 2026-10-08

### Added

- **Contact groups sync both ways.** Adding a contact to a Proton group, or
  removing it, in the phone's Contacts app is sent to Proton at the next
  sync; before, the next sync undid it. Proton keeps groups on email
  addresses: joining a group adds all of the contact's addresses, leaving
  removes all of them, and a contact without an email cannot join one (the
  change is listed as refused, and discarding it puts Proton's groups back).
  Changes made on Proton meanwhile are kept. Creating, renaming or deleting
  groups still happens on Proton's web app, and contact groups need a paid
  Proton plan. In Android's own Contacts app groups are called labels. The
  FAQ explains the differences (ADR-0027).

### Fixed

- **New contacts can be saved to Proton from the phone's Contacts app.**
  The account now declares which fields can be edited, which contacts
  editors require before they count an account as writable. Samsung
  Contacts did not list it under "Save contact to"; it now does, as
  "PContacts". Android's own Contacts app (AOSP, GrapheneOS) treated the
  account as read-only for the same reason; there, new contacts can now be
  saved to Proton and Proton contacts edited in place. The editors offer
  only the fields pcontacts syncs, plus phonetic names, which Android
  requires and which stay on the phone.
- **A password that does not open the account's keys** is explained
  after the 2FA code too; before, that step showed only a generic error.

### Security

- **A Proton account whose key has no salt** (a very old account Proton
  never upgraded) is refused at sign-in, with a message to sign in once
  at proton.me, which upgrades it. 2.2.1 would have used — and stored,
  sealed — the account password itself as the key password; pcontacts
  never stores a password.

## [2.2.1] - 2026-10-06

### Fixed

- **Accounts in Proton's two-password mode can sync**
  ([#65](https://github.com/andreabenetton/pcontacts/issues/65)). Sign-in
  now asks for the second (mailbox) password after the login password and
  the 2FA code, as Proton's web client does; before, every sync failed
  with "sign in again", which never helped.
- **A password that cannot open the account's keys is refused at
  sign-in**, with an explanation, instead of letting sign-in succeed and
  every sync fail afterwards.
- **A session revoked on the web** (signed out of all devices, password
  or two-password mode changed) now asks you to sign in again. Before,
  every sync failed and was retried every half minute, the card stayed on
  "Sync in progress" and Sign out was greyed out.
- **An extra encryption key that does not open** (for example one from
  before a password reset) no longer stops the sync; it is skipped, as
  on the web.

### Changed

- **When the account's encryption key does not open**, the log now says
  why — a wrong password, or a key protection this version cannot read —
  instead of only `KEY_UNLOCK_FAILED`, so a report can name its cause.

## [2.2.0] - 2026-10-02

### Fixed

- **A contact deleted on the phone and then changed on Proton** within
  the hour before the deletion is sent was deleted anyway, losing the
  change made on Proton. The deletion is now held back and you choose:
  delete it anyway, or keep Proton's version and put it back on the
  phone (ADR-0017 amendment).
- **A contact restored on the phone** within that hour (an undo in the
  Contacts app, a restore by another app) was still deleted on Proton
  when the hour ran out, and then removed from the phone again. The
  restored contact now cancels its pending deletion.
- **A contact deleted on the phone and also on Proton** in that hour
  was flagged as a conflict ("deleted on Proton after it was changed on
  this phone"), whose "phone version" would even have recreated it. Both
  sides agree, so it is now simply removed.
- **A deletion Proton refused** was queued again on every sync, piling
  up beside the failed one, and "Discard" could not make it stop.
  The failed deletion now waits for Retry or Discard, and Discard keeps
  the contact on the phone, as cancelling a deletion does.
- **Two-factor recovery codes** could not be typed: the code box took
  digits only. "Use a recovery code" now switches to a box that takes
  them as Proton's web client does.
- **A contact changed on the phone and deleted on Proton** before the
  change was sent landed in "failed changes" (Proton code 2501) as well
  as among the conflicts. Proton's "does not exist" answer is now read
  as the deletion it is: only the conflict remains, and a pending
  deletion of such a contact simply completes.

### Changed

- **When Proton stops accepting this version** of pcontacts, the
  notification now says the app needs an update, instead of "Proton
  verification required" with a verification screen that could not help.
- **An imported contact in a sync conflict** says it needs your decision
  and points to the conflicts, instead of "Not added — see the failed
  changes", which did not list it.
- **A deletion waiting out its hour no longer makes the card say
  "Changes waiting to sync"** right after a sync: it has its own row, and
  the headline says "Up to date" when nothing else is queued.
- **Offline, "Sync now" says "Waiting for a connection…"** instead of
  "Sync in progress" with a moving bar that never ended; the sync starts
  by itself when the connection is back.
- **A pending deletion is no longer counted twice** on the sync card, as
  "1 change pending sync" and again in its own deletion row.
- **Conflicts of different kinds** are no longer all described with the
  reason of one of them ("Deleted on Proton…" over a notes conflict):
  the line under the list names the reason only when they share it.
- **"Delete anyway"** (a contact changed on Proton after you deleted it
  here) deletes it at once instead of waiting another hour.
- **Signed out, the app opens on the sign-in form** instead of a page
  with a Sign in button. The form looks like the app's main screen (the
  Account section, the dependency badge, the GitHub link, the "Not
  affiliated with Proton AG" line); Back closes the app.
- **Every screen ends with "Not affiliated with or endorsed by Proton
  AG."**, the two-factor step, Dependencies, Import and the contacts-access
  and de-Googled ROM pages included, and Proton's captcha page when
  sign-in asks for one.
- **The sign-in form is easier to fill**: password managers (Proton
  Pass, Bitwarden…) recognise the username and password fields and can
  save the login, the keyboard opens on the username, a failed attempt
  marks the fields and asks for the password again, and the form scrolls
  above the keyboard on small screens.
- The password field shows and hides the password with the usual eye
  icon instead of a "Show" text button.
- **The two-factor step sends the code by itself** at the sixth digit,
  as Proton's web client does, opens with the keyboard up, and lets a
  password manager fill the code.
- **German:** the app says "Sie" throughout (the sign-in screens said
  "du"), and "last check" / "last sync" times read "vor 2 Stunden"
  instead of "Vor 2 Stunden" mid-sentence.
- **Sign-out asks first**, saying that the Proton contacts leave this
  phone, nothing is deleted on Proton, and changes not synced yet are
  lost.
- **Failed changes say why in plain words** ("Proton refused this
  change", "This contact is no longer on this phone"), with the technical
  code kept below in small print for bug reports.
- **The import dialog of a contact that can be moved** no longer says
  "the originals stay where they are" above "Move to Proton": it says
  that Create copies and leaves the original.
- **Resolving a conflict or retrying a failed change starts a sync**, so
  the choice reaches Proton at once instead of waiting for the next
  scheduled run (up to 12 hours away).
- **The sync card gives its status the full width** and puts "Sync now"
  on its own row, so longer translations of the headline and the stage
  texts are no longer squeezed beside the button
  ([#61](https://github.com/andreabenetton/pcontacts/issues/61)).
- **Several pending deletions** show as one row on the card that opens a
  dialog listing them, each with Cancel; a deletion shows the contact's
  name instead of its Proton id where the phone still has it.
- Import details: the dialog is titled "Move or copy to Proton" when it
  offers the move; the bulk result names only the counts above zero; the
  number of contacts to be moved has its own line instead of wrapping
  the Import button.

## [2.1.0] - 2026-09-24

### Changed

- **The sync card names each stage of a run with its own count**:
  "Connecting to Proton", "Sending changes to Proton: 2 of 7",
  "Checking contacts",
  "Downloading contacts: 3 of 7", "Saving to your contacts". The
  download count is the contacts that changed on Proton, not every
  contact on the account — a sync with 7 changes no longer counts to
  902. A stage with nothing to do is not shown.
- The sync card shows the contact count and "Last sync" on separate
  lines.

### Fixed

- **The import screen's result messages never showed** ("3 created in
  Proton…"): each was cancelled the instant it appeared.
- **Birthdays, nicknames and websites added on the phone were lost.**
  They were never sent to Proton, and the next change to the contact on
  Proton deleted them from the phone. Birthday, anniversary, nickname
  and website now sync both ways (ADR-0023 amendment). The first sync
  after the update rewrites every contact once; a value only the phone
  holds is sent to Proton first, and a birthday that differs between
  the phone and Proton is put to the user as a conflict. A birthday
  without a year travels as text: Proton's web view shows it as
  `--06-12`, and its edit form shows an invented year until the field
  is changed.
- **Import details from linked contacts** also offers birthday,
  anniversary, nickname and website from the other copies of a contact.
- **Contacts deleted on a Samsung came back.** Samsung Contacts moves a
  deleted contact into its Recycle bin, hidden from sync apps, so the
  deletion never reached Proton and the next sync recreated the contact.
  On a phone with such a bin, a synced contact that disappears is now
  put to the user — delete it from Proton, or put it back — instead of
  being recreated (ADR-0022 amendment). Found on a Samsung A40
  (Android 11).
- **"Overdue" next to a recent "Last sync"**. Overdue was measured from
  the last sync that settled everything, so a contact left in conflict
  kept the card overdue while syncs kept running. It is now measured
  from the last completed sync — the time the card shows — and a
  contact waiting for a decision gets its own headline: "A contact
  needs your decision".

### Added

- **Move a doomed contact into Proton** (ADR-0026). A contact saved under
  the bare "PHONE" storage (WhatsApp's save screen does this) is deleted
  by Android at the next account change. When it has no Proton copy, the
  import dialog now offers "Move to Proton": the contact itself moves into
  the Proton account, keeping its favourite star, ringtone and links, and
  the next sync creates it on Proton. The list marks such contacts
  ("Android will delete this · moves to Proton"), and ticking them and
  pressing Import moves them too; one that would lose a detail Proton
  does not keep is marked "open to review" and only the dialog, which
  names the loss, moves it. With a Proton copy the import adds details
  to it as before.
- **A 3-hour sync interval** on the slider, between 1 and 6 hours.

## [2.0.0] - 2026-09-22

### Added

- **Contribute section** at the bottom of the main screen — a word on the
  repository and "buy me a coffee" with a bitcoin address that is copied
  with a tap — and a GitHub mark at the top right of the app bar that
  opens the source repository in the browser.
- **Dependency audit in the app** (ADR-0024). A "Dependencies" chip
  next to the version opens a screen listing every shipped artifact
  with version, license and known advisories linked to osv.dev. The
  list is a snapshot generated at build time from one osv.dev query and
  committed to the repository; CI fails when it no longer matches the
  resolved classpath or when osv.dev reports an open advisory it does
  not list. By default the app looks nothing up while it runs, so an
  advisory published after the release shows up with the next one. A
  snapshot shipped with an open advisory is announced once per version
  by a notification. OWASP Dependency-Check runs in CI as well, against
  the National Vulnerability Database, on every push and weekly, and
  fails on an unsuppressed score of 7.0 or higher; the notes of its
  reviewed suppressions are what the screen gives as the reason an
  advisory does not apply, and a scanner mismatch leaves the artifact
  green rather than amber.
- **Optional runtime advisory check** (ADR-0025), off by default. A
  switch in Privacy says in plain words what leaves the device: the
  list of this version's artifacts, sent once a day to osv.dev, which
  then sees the device's address and can infer the app from the
  artifacts asked — a privacy-versus-security trade-off left to the
  user. Only while it is on does the chip carry a verdict, from osv.dev
  alone: "Dependencies OK", assessed (amber) or vulnerability (red).
  New advisories appear on the Dependencies screen with their osv.dev
  link and are announced once; a "Check now" runs the check on demand.
  An advisory can be muted, which counts as assessed until the artifact
  changes version. Nothing else in the app depends on the answer.
- **Import details from linked contacts** (ADR-0023). The app lists
  every contact that exists only in other providers (WhatsApp,
  Telegram, device-local, …) or whose Proton copy lacks details, with
  the providers' icons. Each contact can be reviewed field by field and
  the chosen details copied into the Proton copy — or a Proton copy
  created when there is none. Search, filters and bulk import are
  available; imported rows show "Syncing…" then "Added to Proton".
  The flow is one-way: other apps' contacts are never modified.
- **Contact-access transparency.** The Privacy section lists the
  user-installed and the OS-installed apps that hold the Contacts
  permission, with their icons, and opens the system page where the
  permission can be revoked (with directions when Android only
  exposes a page nearby).
- **"De-Googled Android ROMs" screen** explaining the term and listing
  GrapheneOS, CalyxOS, iodéOS, /e/OS, LineageOS for microG, LineageOS,
  ShiftOS-L and Replicant with their approach to Google services and a
  link to each official site (opened in the browser). Reached from the
  OS-installed-apps notice and from the sign-in screen while the
  Contacts permission has not been granted yet.
- **Default account for new contacts** button opening the system
  setting (disabled with an explanation where Android has no such
  page).
- The failed-changes dialog opens a contact in the system Contacts app
  on tap. The installed version is shown under the app name.

### Changed

- **One root screen** replaces the launcher and Settings: an app bar
  with the launcher icon and name, then Sync, Contacts, Privacy and
  Account sections. Before sign-in the same shell shows only the
  Account section with a green Sign in; Sign out is red and last.
- **Sync status card** with a headline that reflects real state (up to
  date, overdue, changes waiting, failures, not synced yet), live
  progress "Syncing N of M…", the contact count and a relative
  last-sync time (tap for the absolute time), and tappable rows for
  unverified contacts, pending and failed changes, scheduled deletions
  and conflicts. Sync now sits in the card.
- Sync interval is a stepped slider (Off / 1 / 6 / 12 / 24 h). "Off"
  turns Android's Contacts sync off for the Proton account and any
  interval turns it back on; the slider reflects a switch flipped in
  Android Settings, and when the phone-wide "Auto-sync data" switch is
  off the sync card says that only "Sync now" works and opens Android's
  sync settings.
- One sync-state vocabulary (spinner / check / warning) on every
  surface that reports a sync.
- Permissions are requested after sign-in, so a first launch shows the
  sign-in screen undisturbed; the first sync starts as soon as Contacts
  access is granted, whether from the prompt or from system Settings.
  Signing out resets the prompt so the next sign-in asks again.
- Login and two-factor screens use the same shell and section style as
  the app, with keyboard Next / Done actions; the two-factor prompt
  names the Proton code.
- Screen-reader labels for import checkboxes and the interval slider.
- All new text is available in English, German, Spanish, French,
  Italian, Russian and Simplified Chinese.

### Fixed

- **Editing a contact Proton created by itself now syncs.** A contact
  Proton auto-saved from a sent mail is stored as a single clear-text
  card; a rename or any edit of it on the phone was refused by Proton
  ("HTTP 400") and parked as a failed change. The update now rebuilds
  such a contact into the signed and encrypted cards Proton's own client
  writes, as vCard 4.0. A refused change also records Proton's error
  code next to the HTTP status.

- **Three-way merge used an empty base.** A field deleted on Proton was
  resurrected from the phone and a field deleted on the phone was
  resurrected from Proton, and unchanged fields could read as
  conflicts. The merge now runs against the real last-known server
  state, kept per contact sealed under the device Keystore; a missing
  base is shown as a conflict, never merged as empty.
- **Conflicts can now be resolved.** "Use phone version" pushes the
  local contact as-is; "use Proton version" makes the next sync
  rewrite it. Before, both choices re-entered the same conflict.
- **Outbox no longer queues duplicates.** Edits to the same contact
  coalesce into one pending change, so two edits between syncs are one
  request and a new contact can never be created twice on Proton.
  Deleting a contact that never reached Proton drops the pending
  create instead of creating and then deleting it.
- **Android's sync switch is honoured.** The periodic background sync
  and the refresh after a permission grant no longer bypass "Sync off"
  in Android Settings; only "Sync now", sign-in and a linked import do.
- **Verification during two-factor sign-in works.** A captcha demanded
  while entering the code opens the verification page and returns to
  the code screen for a fresh code, instead of a dead-end error. One
  demanded after the code was accepted resumes sign-in on the same
  session — it never asks for another code.
- **An edit on the phone no longer erases what Proton knows and the
  phone cannot show.** An update now patches the contact's current
  cards on the server: birthdays, websites, nicknames, groups, e-mail
  parameters, keys and any other property outside the phone's model
  survive an unrelated local edit (ADR-0017, Choice 2C).
- **A newer Proton photo survives an unrelated local edit**, and a photo
  changed on both sides is a conflict like any other field.
- **A Labels outage no longer wipes group memberships.** While the
  label list is unavailable the memberships already on the phone are
  kept and the contacts are re-checked once it is back.
- **A contact reduced to a name on Proton is updated on the phone**,
  instead of keeping its stale phone number or e-mail forever.
- **A detected conflict can no longer be wiped out by the pull that
  follows the push.** A row the phone still owns a change to — a
  conflict awaiting the user, or a change still queued or quarantined —
  is neither overwritten by the server version nor deleted when the
  server no longer has the contact. A contact deleted on Proton after it
  was changed on the phone becomes a "deleted on Proton" conflict: the
  phone version creates it on Proton again, the Proton version deletes
  it here too. Only the user's decision returns such a row to normal.
- **A create is counted as done only with a confirmed server identity.**
  An accepted batch without an item, or an item without a contact, is
  settled by the identity lookup or stays queued and is retried; before,
  it could be dropped from the outbox as "created" with no server id,
  leaving the contact permanently unsynced. A delete whose acknowledgement
  is missing is likewise retried instead of taken as done.
- **Leaving the sign-in flow by any route wipes the half session.**
  System back on the code screen now aborts the login like the explicit
  cancel does, so no partial tokens stay in the secret store.
- **Cancelling a sync no longer marks the pending change as failed.**
- **Cancelling a deletion brings the contact back** on the phone (or
  re-fetches it) instead of only forgetting the queued delete.
- **Import details** re-reads the contact when you confirm and asks you
  to look again if it changed meanwhile; an imported row says "Added
  to Proton" only once Proton accepted it, otherwise it says waiting or
  failed.
- **A create whose answer was lost** is recognised on Proton by its
  identity instead of being sent again or reported as failed.
- **"Up to date" means it**: a run that left contacts or changes behind
  shows attention, and the card shows when the last run happened. A
  background sync that leaves contacts or changes behind also posts a
  notification, once per change of the count and taken down by the
  next clean run; a sync started from the app stays quiet because the
  card is on screen.
- Two postal addresses that share a street and city are no longer
  treated as the same address.
- Leaving the sign-in flow half-way now wipes the partial session at
  once; a rotated token pair is stored in one write.
- The sync card no longer says "Last sync: In 0 minutes" right after a
  sync completes.
- The import list keeps its scroll position across the rescan that
  follows an import.

### Security

- **Sign-out is durable.** Secrets are wiped with a synchronous commit
  and the Keystore key is deleted and verified; if that fails the app
  stays signed in and says so instead of leaving secrets on disk. Sign
  out also forgets the account's sync bookkeeping.
- **Secrets are sealed by the Android Keystore directly.** The
  deprecated `androidx.security:security-crypto` (alpha) and Tink are
  gone. After updating from 1.x, sign in again once: the old session
  material cannot be carried over, so on first start the app signs the
  account out by itself and the sign-in screen explains why. This is a
  full resync: the synced contacts are removed from the phone and every
  one of them is downloaded again on the first sync after sign-in;
  local edits not yet pushed at that moment are lost, and stars,
  ringtones or links set on those rows on the phone are not kept. A background
  sync that runs before the app is opened posts the same explanation
  as a notification. Without Contacts access the sign-out waits for
  the permission instead of crashing at launch, and runs as soon as
  it is granted. The "sign in again" notice is posted the moment the
  update is installed, as a heads-up alert on its own high-importance
  channel, so nobody has to discover it at the next sync; F-Droid's
  "What's new" for this version leads with the same line.
- **The sync-adapter and authenticator services are no longer
  exported**, and the sync binder is handed out only to the system's
  sync-adapter bind.
- **The verification WebView is locked to `https://verify.proton.me`**
  for the document and navigation, to `proton.me` hosts for
  subresources, and its bridge accepts a single, bounded ASCII token
  only from that page. The verification URL is built with proper
  encoding.
- **"Send via Proton Mail" validates its caller's URI**: it acts only on
  a Contacts row of its own type under the pcontacts account.
- **CI actions are pinned to commit SHAs**, releases run in a protected
  environment and re-run the verification gates before signing, and
  the emulator matrix now includes API 35. A release tag must name the
  app's version and must point at a commit the build workflow passed
  in full.
- **Address keys are trusted only with a valid Token signature**
  (ADR-0020): a key whose Token is unsigned or signed by a foreign key
  is skipped and never used to verify contact cards.
- **Proton's own error codes inside successful HTTP answers are
  refusals**, never read as data; per-item codes of batch calls too.
- WorkManager updated to 2.11.2.

## [1.7.2] - 2026-09-19

### Security

- Updated Apache FreeMarker to 2.3.35, fixing a path-traversal advisory
  (CVE-2026-84939) in the version pulled in transitively by the vCard
  library. The affected template feature is not used by pcontacts, so
  the flaw was not reachable; this is a hygiene update.

### Changed

- Dependency and toolchain maintenance: BouncyCastle 1.86, Kotlin
  2.4.20, KSP 2.3.12, Android Gradle Plugin 8.12.3, and test-library
  updates. No user-facing behavior change.

## [1.7.1] - 2026-09-18

### Fixed

- New contacts created on the phone in the Proton account now sync up
  to Proton instead of silently failing with "contact not found
  locally."
- Editing a contact that was imported without a vCard UID now syncs
  back to Proton instead of failing. Such edits were rejected by the
  server (HTTP 400) because the update omitted the required UID.
- Failed-change reasons shown in Settings are now legible (e.g.
  "HTTP 400") instead of an obfuscated release-build class name.

## [1.7.0] - 2026-09-05

### Added

- The launcher and Settings screens now show a live "Sync in
  progress…" indicator while a sync is actually running — driven by
  the system sync framework, not just the button press. Settings also
  shows the previous sync's result (time and outcome, including
  per-contact failure counts) and keeps it on screen until the new
  run completes.

### Fixed

- A wrong or expired two-factor code during sign-in is now reported
  as "Wrong code. Try again." instead of the misleading "Could not
  reach Proton" connection error, and the code can be re-entered on
  the same screen. An invalidated sign-in session (HTTP 401) is
  reported as expired; only genuine transport failures show the
  connectivity message.

## [1.6.0] - 2026-08-29

### Fixed

- Contacts removed from the phone by another app (e.g. a
  duplicate-cleanup tool) are now restored from Proton on the next
  sync, even when the Proton contact itself hasn't changed. Sync also
  detects and removes duplicate copies of the same Proton contact
  inside the pcontacts account — contacts of other accounts are never
  touched — and repairs its bookkeeping when it points at the wrong
  local contact. Pending local deletions are still honoured and are
  never resurrected. (ADR-0022)

## [1.5.0] - 2026-08-05

### Added

- Russian, French, Spanish, and Simplified Chinese translations — both
  in-app and on the F-Droid listing (descriptions and release notes).

### Security

- BouncyCastle updated 1.84 → 1.85, picking up six OpenPGP (bcpg)
  hardening fixes on code paths pcontacts exercises when parsing
  server-supplied key material and contact cards — including
  CVE-2026-59649 (unbounded user-attribute allocation, DoS),
  CVE-2026-12817 (AEAD tag-validation bypass), and CVE-2026-59643
  (silently ignored inline-signature policy failures).

### Changed

- Toolchain: Kotlin 2.4.10, KSP 2.3.10, kotest 6.2.3, kover 0.9.9.

## [1.4.0] - 2026-08-05

### Changed

- **New launcher icon** — the three-node cluster mark with a
  violet-to-teal gradient replaces the old person-silhouette icon,
  across adaptive, monochrome, and legacy mipmap assets.
- Notifications now use a proper monochrome status-bar icon instead of
  misusing the launcher icon.

### Fixed

- **Ungrouped Proton contacts synced but stayed invisible on Contacts
  Providers with AOSP-default account settings (e.g. Mudita Kompakt).**
  The app never wrote the account-level `ContactsContract.Settings` row,
  and AOSP defaults `ungrouped_visible=0` for sync-adapter accounts, so
  contacts without a label were hidden from the device Contacts app even
  though they synced correctly. The row (`should_sync=1`,
  `ungrouped_visible=1`) is now written after login and re-ensured
  (idempotent upsert) at the start of every sync. Login also requests an
  immediate first sync instead of waiting for the scheduler.
- **The human-verification screen crashed on devices without a WebView
  provider** (possible on de-Googled distributions such as MuditaOS).
  It now detects the missing provider, logs, and cancels cleanly back to
  the login flow instead of crashing; all existing WebView security
  constraints are unchanged.

## [1.3.4] - 2026-07-28

### Fixed

- **Contacts failed to sync on release (F-Droid/signed) builds.**
  R8/minification tree-shook ez-vcard's reflectively-invoked
  `parameter`/`util` members (only `io.scribe` + `property` were kept),
  so every contact threw `NoSuchMethodException` during vCard parsing
  and was skipped — the account synced 0 contacts. Debug builds, being
  un-minified, were unaffected, which is why it only surfaced in the
  field. Added keep rules for the reflective packages (without dragging
  in ez-vcard's unused hCard/jsoup/freemarker path). Diagnosed live on
  a release build via 1.3.3's new production logging.

### Changed

- Sync failure logs now include the third-party throw-site frame
  (redacted, no contact content), so library-level bugs like the above
  are pinned directly instead of collapsing to the app boundary.

## [1.3.3] - 2026-07-28

### Fixed

- Sync is now resilient to individual bad contacts: a contact that
  fails to fetch, decrypt, or parse is skipped and counted instead of
  aborting the entire sync (one malformed contact on a large account
  previously failed every contact).
- Sync errors are classified honestly. Only genuine network/transport
  failures show "check your connection"; other failures (a bug or bad
  data) no longer blame the connection.

### Added

- The launcher reports how many contacts the last sync skipped
  ("N contacts couldn't be synced").
- Production sync logging now captures the real failure location — a
  redacted throwable fingerprint (class + in-project call path + cause
  chain, never any contact content) — and the pull path, which was
  previously wired to a no-op logger, now logs. Field sync failures are
  diagnosable from logcat.

## [1.3.2] - 2026-07-28

### Fixed

- "Last sync" is now recorded per sync run instead of being derived
  from stored contacts. Previously a sync that stored no rows — an
  empty account, contacts filtered out locally, or (most commonly) a
  sync that failed before writing — left "Last sync: never" with no
  indication a sync had run or failed. The launcher now shows a real
  last-sync time (even for a zero-contact account) and a localized
  "Last sync failed …" line explaining the failure (update required,
  sign in again, verification needed, or connection error).

## [1.3.1] - 2026-07-28

### Added

- Proton-style adaptive launcher icon: a Proton-purple → violet
  gradient tile with a single white contacts glyph, plus a monochrome
  layer for Android 13 themed icons.

### Changed

- Login failures now show clear, localized messages for every failure
  reason. Previously five reason codes (including the pinned-modulus
  MITM check and app-version rejection) leaked a raw internal token to
  the user; the modulus failures now surface a security warning and an
  out-of-window app version prompts an update. All login/2FA error
  strings are localized (en/it/de).

### Fixed

- The launcher home screen now updates its "Synced" count and "Last
  sync" line live when a sync completes while it is foregrounded (e.g.
  the initial sync right after sign-in), instead of only on the next
  resume.

## [1.3.0] - 2026-07-28

### Changed

- Build now compiles against Android 16 (compileSdk 36).
- Dependency updates: OkHttp 5.4.0, Kotest 6.2.2, Kover 0.9.8,
  KSP 2.3.9.

### Documentation

- Verified the `x-pm-appversion` acceptance window against the live
  Proton API (2026-07-28): `android-mail@2.0.0`–`3.0.12` are accepted
  for the direct `auth/info` SRP flow; `3.0.13` and newer (including
  the current 7.x line) return `401`. The pinned value stays at
  `android-mail@3.0.12`; it is a client identifier, not the latest
  app version. See `docs/API_RESEARCH.md` §2.

## [1.2.0] - 2026-06-22

### Added

- Second Settings transparency banner dedicated to preinstalled
  system apps that hold `READ_CONTACTS` (Google Play Services,
  Google Contacts, Gmail, OEM dialer / messaging / assistant). The
  existing user-app banner intentionally filters this category out;
  the new banner surfaces it explicitly and tap-expands into a
  dialog listing each package. Rendered in `errorContainer` color
  to distinguish from the neutral user-app banner. Detail copy
  recommends GrapheneOS / LineageOS as the remediation — the
  platform permission model is outside pcontacts' reach. Strings
  shipped in `en`, `it`, `de`.
- README "Known gaps" entry #1 covering the OS-level exposure: once
  contacts land in `ContactsContract`, every preinstalled system
  app with `READ_CONTACTS` can read them; pcontacts cannot mediate
  that.

### Fixed

- Settings screen drew behind the transparent status bar on
  Android 15+ (`targetSdk = 35` enforces edge-to-edge). The bare
  `Surface(modifier = Modifier.fillMaxSize())` had no inset
  awareness; both the "No Proton account. Sign in from the
  launcher." text and the signed-in `SettingsScreen` rendered
  flush to the top of the window. `Modifier.systemBarsPadding()`
  now applies. Reported by `@ianrosswilliams` during F-Droid
  device testing on Pixel 8 Pro / Android 16.

### Changed

- `LogoutHelper` constructor now takes an optional
  `ioDispatcher: CoroutineDispatcher = Dispatchers.IO`; both
  `withContext` calls route through it. Matches the manual-DI
  pattern used by ViewModels (no DI framework — see `CLAUDE.md`).
  Source-compatible with the previous single-arg call site.

### Internal

- detekt: `:app:detektDebug` / `:app:detektMain` /
  `:app:detektRelease` now pass alongside the existing `:detekt`
  root task. The remaining `RedundantSuspendModifier` cases are
  file-level `@Suppress`ed with a leading rationale comment — the
  rule requires Type Resolution to be accurate, and we don't run
  detekt with TR.
- CI: reproducible-build job now copies the unsigned APK that AGP
  actually emits (path drifted with the
  `base.archivesName = "pcontacts"` rename); OWASP scan scoped to
  the release runtime classpath with two false-positive CVEs
  suppressed.
- Live-API canary alignment: `LiveProtonWriteTest` skips on
  non-`Success` login so the canary mirrors the orchestrator's
  control flow exactly.

## [1.1.0] - 2026-05-29

### Added

- Multi-key contact decrypt (ADR-0020). Sync now fetches
  `/core/v4/addresses`, decrypts each AddressKey's Token under the
  user primary, unlocks the address keys, and unions all unlockable
  user + address private keys into the decrypt path. Previously the
  first contact encrypted to an address key (the common case on real
  Proton mailboxes) aborted sync with
  `no encrypted data block for any of our N key(s)`.
- "Send via Proton Mail" per-email action chip (ADR-0021). One
  chip per email address on a Proton contact, rendered next to the
  Email row in the system Contacts app. Tap routes to Proton Mail
  Android via explicit-package `ACTION_SENDTO mailto:`, falling
  back to the Proton Mail web compose URL if the Android app isn't
  installed.
- Tap-to-expand dialogs for the unverified-contacts warning and the
  apps-with-contacts-access banner. The verification banner now
  opens a list of the affected contacts (resolved through
  `ContactsContract` so the user sees the merged display name);
  tapping a row opens that contact in the system Contacts app. The
  contacts-access banner collapses its 12-row inline list into a
  scrollable dialog.
- Dedicated 24dp brand drawable for the account-source icon
  Contacts apps render next to each linked-source row. Replaces the
  launcher-mipmap fallback that rendered as a generic silhouette
  in Fossify Contacts.
- README note that the synced list mirrors Proton's full address
  book, including auto-saved senders if the Proton-side setting is
  on. Documents why client-side filtering isn't an option (the
  metadata DTO carries no flag distinguishing manual vs auto-saved
  contacts).

### Fixed

- Sign-in-required notification fired ~10s after every sync on
  2FA accounts. SrpLoginOrchestrator now defers keyPassword
  derivation until after `/auth/2fa` succeeds, so the access token
  carries `scope=full` when `/users` + `/keys/salts` run.
  Previously those calls hit HTTP 403 (scope=self) and the failure
  was swallowed, leaving an unusable half-set-up session.
- WhatsApp / Telegram contact aggregation no longer loses the
  local name. Proton contacts with no FN/N now write a null
  `DISPLAY_NAME`, so Android's aggregator preserves the local
  RawContact's real name instead of overwriting it with a
  synthetic phone-number or email string.
- `StructuredName` Data row is omitted entirely when a Proton
  contact has no name pieces — avoids contributing an empty row
  the aggregator could still resolve to a degenerate default.
- Login orchestrator's diagnostic log line is no longer swallowed
  by the default `NoOpSink`. Debug builds wire `AndroidLogcatSink`
  so failures (KEY_PASSWORD_MISSING, KEY_UNLOCK_FAILED) are
  visible in logcat for on-device diagnosis.

### Changed

- `EmailSyncHash` bumped to a `v2:` format prefix so the writer's
  new chip rows land. First sync after upgrade rewrites every
  existing contact once to migrate the on-device hash; subsequent
  runs return to fast incremental skip. The one-shot rewrite
  takes ~10–12 min on a ~1100-contact mailbox.

## [1.0.3] - 2026-05-28

### Added

- In-app captcha (human verification) flow: when Proton issues a
  `Code 9001` challenge during login or sync, an isolated WebView
  loads `verify.proton.me`. After the captcha is solved, the
  verification token is attached to subsequent requests via
  `x-pm-human-verification-token{,-type}` headers until the session
  invalidates it. Replaces the previous Custom Tabs implementation,
  whose cookie-jar isolation prevented the token from reaching the
  app's HTTP stack. See ADR-0019.

### Fixed

- Stale captcha-token recovery: `Code 12087` ("CAPTCHA validation
  failed") now clears the stored verification token instead of
  looping indefinitely; the next sign-in attempt triggers a fresh
  captcha.
- Five exception-demotion sites that previously swallowed
  `HumanVerificationRequiredException` as generic auth or sync
  failures now propagate it so the captcha UI fires correctly across
  login, 2FA, contact-detail pulls, and outbox pushes.

### Removed

- `androidx.browser` (Custom Tabs) dependency — the in-app WebView
  replaces it.

## [1.0.2] - 2026-05-28

### Fixed

- Login password field uses `KeyboardType.Password` and disables
  autocorrect to prevent Android's input methods from altering
  passwords during entry.
- Crypto: added captured test vector covering `)@` special
  characters in passwords.
- F-Droid build metadata: updated build commit hash to include the
  APK signing-block fix.

## [1.0.1] - 2026-05-27

### Fixed

- Removed sudo block from F-Droid metadata that would fail on Debian
  Trixie build VMs (JDK 21 ships by default, JDK 17 is unavailable).

## [1.0.0] - 2026-05-27

### Added

- Settings screen surfaces which installed apps hold READ_CONTACTS,
  making it visible which apps can read synced Proton contacts.
- Italian and German translations for all new UI strings.

### Changed

- Promoted from pre-release to stable 1.0.0.

## [0.1.0] - 2026-05-25

### Added

- SRP login with TOTP two-factor authentication and modulus signature
  verification against a pinned Proton SRP signing key (ADR-0014).
- Full contact sync: FN, N (given/family/middle/prefix/suffix), EMAIL,
  TEL, ADR, ORG, TITLE, NOTE, IMPP, inline PHOTO, CATEGORIES, and
  Proton LabelIDs mapped to Android group membership.
- Client-side-only OpenPGP decrypt of CLEAR_TEXT, SIGNED, ENCRYPTED,
  and ENCRYPTED_AND_SIGNED contact cards via BouncyCastle (ADR-0007).
- Bidirectional sync with persistent outbox and push-before-pull
  ordering (ADR-0017, ADR-0018).
- Per-field three-way conflict detection with user-facing resolution
  dialog (use phone version / use Proton version).
- Soft-delete with 1-hour grace period and per-contact cancellation
  from the settings screen.
- Incremental sync keyed on server ModifyTime plus content hash to
  skip no-op writes.
- 401 token refresh under single-flight mutex; 429 Fibonacci backoff
  honouring Retry-After; 9001 human-verification surfaced to user.
- Periodic sync via SyncAdapter + WorkManager with configurable
  interval (15 min / 1 h / 6 h / 12 h / 24 h).
- Runtime contacts permission request with explanatory banner UI.
- Notification channels for sync status and action-required alerts.
- AppVersion rejection detection for Proton API drift.
- Secrets stored in EncryptedSharedPreferences under a Keystore AEAD
  key; keyPassword double-wrapped before persistence (ADR-0009).
- Reproducible-build CI gate via diffoscope (ADR-0003).
- OWASP Dependency-Check vulnerability scan (ADR-0015).
- Custom Lint rule blocking direct Log/println calls in core and
  feature modules (ADR-0015).
- Dependency license allowlist enforcement at build time (ADR-0015).
- Manifest invariant enforcement: allowBackup=false, debuggable=false
  on release, dataExtractionRules completeness (ADR-0009).
- F-Droid metadata in fastlane/metadata/android/en-US/.

### Security

- Decrypted contact data is never logged, persisted to disk, or
  transmitted off-device.
- No Google Play Services, no telemetry, no analytics, no remote
  configuration.
- OkHttp DNS resolver rejects hosts not matching *.proton.me.
- SPKI certificate pins for ISRG Root X1 + X2 enforced via OkHttp
  CertificatePinner.

[2.8.1]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.8.1
[2.8.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.8.0
[2.7.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.7.0
[2.6.2]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.6.2
[2.6.1]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.6.1
[2.6.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.6.0
[2.5.2]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.5.2
[2.5.1]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.5.1
[2.5.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.5.0
[2.4.2]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.4.2
[2.4.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.4.0
[2.3.1]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.3.1
[2.3.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.3.0
[2.2.1]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.2.1
[2.2.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.2.0
[2.1.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.1.0
[2.0.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v2.0.0
[1.7.2]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.7.2
[1.7.1]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.7.1
[1.7.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.7.0
[1.6.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.6.0
[1.5.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.5.0
[1.4.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.4.0
[1.3.4]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.3.4
[1.3.3]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.3.3
[1.3.2]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.3.2
[1.3.1]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.3.1
[1.3.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.3.0
[1.2.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.2.0
[1.1.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.1.0
[1.0.3]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.0.3
[1.0.2]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.0.2
[1.0.1]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.0.1
[1.0.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v1.0.0
[0.1.0]: https://github.com/andreabenetton/pcontacts/releases/tag/v0.1.0
