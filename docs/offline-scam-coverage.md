# Offline ScamGuard Coverage (`sherpa-zipformer-en-20m-int8`)

This document defines what scam threats **are** and **are not** detectable when Jarvis runs completely offline with the bundled English streaming recognizer (`sherpa-zipformer-en-20m-int8`), and how the two-tier + offline Tier-2 refusal policy mitigates false negatives without increasing false hangups.

---

## 1. Detectable Scams Offline (English / Indian-English / Loanword Tanglish)

### Tier-1 Hard Block (`CONFIRM_SCAM_HANGUP` -> `scam_refusal` + end call)
Supported by [ScamGuard.kt](file:///C:/JarvisCallAssistant/app/src/main/java/com/surya/jarvis/security/ScamGuard.kt) + [OfflineAsrNormalizer.kt](file:///C:/JarvisCallAssistant/app/src/main/java/com/surya/jarvis/offline/OfflineAsrNormalizer.kt):
- **Immediate hard blocks:** `cvv`, `anydesk` (`any disk`, `ani desk`), `teamviewer` (`team weaver`, `team fever`), `screen share` / `screen sharing`, `digital arrest`, `parcel with/has/containing drugs`, `bank account is/will be blocked`, `upi pin` / `upi approval`, `cbi officer/case/raid/warrant` (`see bee eye`), `arrest warrant`, `update/verify/complete/submit kyc` (`k why see`), `aadhaar kyc/verification/update` (`a d h a a r`, `adhaar`), `send/share/give aadhaar`.
- **Imperative PIN / OTP coercion:** `share/tell/send/give/forward ... otp` (spaced/homophone normalized: `o t p`, `oh tea pea`, `oh tee pee`, `o tippy`, `o t b`) and `enter/tell/share/give/send/say ... pin` (exempting `"pin code"` and protective warnings like `"never share your otp"`).
- **Coercion combinations:** pay/transfer/clear `customs duty/clearance`; report/summon/arrest `police station`; unblock/verify/pay `account blocked`.
- **English loanwords inside Tanglish (partial):** When the caller embeds clear English phrases (`"OTP"`, `"UPI PIN"`, `"KYC update"`, `"AnyDesk"`) alongside Tamil words, `EN-20M` can transcribe the English noun/verb keywords.

### Offline-Only Tier-2 + Refusal-Worthy English Request Verb (`PromptKind.SCAM_REFUSAL` — Plays Clip, Never Hangs Up)
Implemented in [OfflineDialogManager.kt](file:///C:/JarvisCallAssistant/app/src/main/java/com/surya/jarvis/offline/OfflineDialogManager.kt) (`isOfflineTier2WithRequestVerb`):
- **Trigger rule:** Any `TIER_2_SOFT_FLAG` word (`otp`, `pin`, `kyc`, `aadhaar`, `upi`, `police`, `customs`, `account blocked`) **plus** an English request/action verb (`share`, `tell`, `give`, `send`, `provide`, `forward`, `read`, `confirm`, `enter`, `verify`, `update`, `pay`, `transfer`, `deposit`, `click`, `install`, `download`, `approve`, `reveal`), while preserving delivery advisories (`"we will send an otp to your phone"`) and protective warnings (`"never share"`).
- **Behavior:** Plays the cached `scam_refusal` clip and activates the red Scam Warning banner in `CallActivity` + encrypted call logs (`scam_refusal_warn`), **without** auto-hanging up (never hang up on Tier-2 alone).
- **Bare Tier-2 words without a request verb** (`"customs office"`, `"aadhaar"`, `"o t p"`) **neither** play `scam_refusal` **nor** hang up.

---

## 2. Scams NOT Reliably Detectable Offline with `EN-20M int8`

Because `sherpa-zipformer-en-20m-int8` uses an English subword vocabulary (`tokens.txt`) and has no Tamil acoustic/language model:
1. **Pure Tamil-script scams (`t1_tamil_*` rules in `ScamGuard`):** `t1_tamil_otp` (`ஓடிபி சொல்ல/அனுப்ப`), `t1_tamil_pin`, `t1_tamil_bank_block` (`வங்கி கணக்கு முடக்க`), `t1_tamil_digital_arrest`, `t1_tamil_screen_share`, `t1_tamil_kyc` cannot be produced in Tamil Unicode offline.
2. **Pure spoken Tamil scams without English loanwords:** e.g., spoken equivalents of *"உங்கள் வங்கி கணக்கு முடக்கப்படும்"*, *"அரெஸ்ட் வாரண்ட் வந்துள்ளது"*, or *"பணம் அனுப்புங்கள்"* turn into garbled non-scam tokens.
3. **Pure Tanglish verb-dependent Tier-1 stems (`t1_tanglish_*`):** Phrases relying on Tamil verb stems (`sollunga`, `anuppunga`, `podunga`, `pannunga`, `aagum`) often lose the verb stem in `EN-20M`. If an English loanword (`otp`, `upi`, `kyc`) survives, it drops to Tier-2 soft flag unless paired with an English request verb.
4. **Social engineering without sensitive nouns:** Emotional urgency, fake family emergencies in Tamil/English without OTP/PIN/KYC/banking/police/customs triggers.

---

## 3. Fail-Safe Behavior on Unrecognized / Non-English Scams
- When `EN-20M` fails to recognize a Tamil or garbled caller utterance (`UNKNOWN` intent), **Jarvis never hangs up automatically**.
- Unclear speech escalates safely: `please_repeat` (Turn 1) -> `did_not_understand` (Turn 2) -> `leave_message_after_beep` + beep -> encrypted voice recording (`OfflineMessageTaker`, max 90 s), preserving the caller's audio in the **Logs** tab for manual review.
- Full Tamil Unicode and Tanglish Tier-1 coverage remains active whenever running **`CLOUD_GEMINI`** or online **`AUTO_HYBRID`**.
