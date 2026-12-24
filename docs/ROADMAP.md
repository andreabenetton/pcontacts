<!--
  SPDX-License-Identifier: GPL-3.0-only
  SPDX-FileCopyrightText: 2026 pcontacts contributors
-->

# Roadmap

> This is the public-facing subset of the internal plan. Open an issue before starting work on any unchecked item.

What has shipped is recorded in the [CHANGELOG](../CHANGELOG.md).

## Next

- [ ] Multi-account support
- [ ] FIDO2/WebAuthn 2FA
- [ ] Sign-in on accounts with Proton Sentinel: Proton can ask for a code sent to the recovery address or phone, or for approval from another device; the app shows only the captcha and now says so (#112). Not always asked: a Sentinel test account signed in normally, and a user signed in on 2.7.0 with Sentinel on
- [ ] Post-quantum (PGP v6) keys: the crypto is tested against Proton's own library, on the JVM and on Android, and since the session-first sign-in (ADR-0028, 2.7.0) Proton lists the app's session as post-quantum capable; one user confirms that 2.7.0 signs in on an account that opted in (#112, 2026-12-24); not yet validated on an account of the project's own, nor confirmed by the other users who reported the failure with 2.6.2 and earlier (#112, #120)

## To investigate

Risks the reviews of 2026-11-17 and 2026-11-18 found in the code; whether Proton's side can
produce them is not known.

- [ ] Two versions of a contact with the same `ModifyTime`: the pull skips on an equal time. Needs a live test or a guarantee from Proton
- [ ] A card type this version does not know is dropped when its contact is written back. None is in use today; a write should be refused while such a card is present

## To validate

Built and tested here, not yet against the real thing.

- [ ] Accounts whose keys an organization manages: try a real organization account
- [ ] AEAD-encrypted cards: the integrity vectors are made by BouncyCastle; add some from OpenPGP.js or a live account
- [ ] A contact too large for the phone's contacts is skipped and counted as failed: find what size Proton accepts, and name the contact to the user

## Possible improvements

- [ ] Send unchanged signed cards back byte for byte instead of signing them again (Proton's web app signs again too)
