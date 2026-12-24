# Jarvis Offline Dialog v2 — Weak-ASR Design Spec (Step 1 / Part A)

> **Status:** This v2 flow remains a design proposal. The repository has an `OfflineDialogManager` and `OfflineAsrNormalizer`, but this document’s proposed one-question state flow, `PhoneticDomainMatcher`, DTMF detector, and proposed prompt clips are not implemented as specified here. Reconcile this proposal with current source and tests before treating it as the implementation plan. No audio generation is implied by this document.
> **Target Device:** Xiaomi Redmi 7A (`pine`, `16 kHz` HAL / `8 kHz` cellular narrowband `VOICE_DOWNLINK`), bundled `sherpa-onnx-static-2.0.3.aar`.

---

## 1. Problem Summary & Design Goals

Weak on-device ASR over `8 kHz` compressed cellular speech fails on open-ended multi-clause questions (`"May I ask who is calling and what it is regarding?"`) and long unconstrained sentences, while narrow keyword matching classifies valid callers as `UNKNOWN` and repeats generic prompts.

**Dialog v2 goals:**
1. Identify Jarvis as an **AI call assistant** in the initial greeting.
2. Replace open-ended/compound prompts with **one short closed question per turn** (`Yes/No` or one-word app choice).
3. Map noisy transcripts via a **constrained domain vocabulary + Indian-English/Tanglish phonetic & fuzzy matcher** (`PhoneticDomainMatcher`), guarded against false positives on ordinary words.
4. Keep **in-decoder hotword biasing (`modified_beam_search`) marked as Zipformer-only** (not supported by `OfflineWhisperModelConfig` in `sherpa-onnx 2.0.3`).
5. Gate any **in-band Goertzel DTMF keypad fallback** behind a real `VOICE_DOWNLINK` **feasibility probe first** before writing detector code.
6. Preserve all existing safety invariants: **never auto-hangup on unclear/`UNKNOWN`/blank speech**, **never auto-hangup on Tier-2 scam terms alone**, and **never generate `.wav` files without explicit approval**.

---

## 2. New Dialog State Diagram (One Question Per Turn)

```mermaid
stateDiagram-v2
    [*] --> AskIsDelivery: "Call active -> play greeting_closed (AI assistant + 1 question)"

    state AskIsDelivery {
        [*] --> ListenYesNoOrApp
        ListenYesNoOrApp --> ConfirmGateDrop: "App matched (swiggy..zepto)"
        ListenYesNoOrApp --> AskDeliveryApp: "Yes / Delivery keyword / DTMF 1"
        ListenYesNoOrApp --> AskLeaveMessage: "No / Personal keyword / DTMF 2"
        ListenYesNoOrApp --> ScamRefusalEnd: "ScamGuard Tier-1"
        ListenYesNoOrApp --> ScamWarnContinue: "Offline Tier-2 + RequestVerb"
        ListenYesNoOrApp --> SpamEnd: "Spam/Sales matched"
        ListenYesNoOrApp --> RetryDelivery: "Unclear Turn 1"
        RetryDelivery --> AskDeliveryApp: "Yes / Delivery"
        RetryDelivery --> ConfirmGateDrop: "App matched"
        RetryDelivery --> AskLeaveMessage: "No / Unclear Turn 2 / DTMF 2"
    }

    AskDeliveryApp --> ConfirmGateDrop: "App matched or generic parcel/DTMF 1"
    AskDeliveryApp --> RecordMessagePrompt: "No / Personal / Unclear"

    ConfirmGateDrop --> GoodbyeDelivery: "Yes / OK / 5s Silence"
    ConfirmGateDrop --> RecordMessagePrompt: "No / DTMF 2 (wants to speak/leave msg)"

    AskLeaveMessage --> RecordMessagePrompt: "Yes / Message / Silence / DTMF 2"
    AskLeaveMessage --> GoodbyePlain: "No (explicitly declines message)"

    RecordMessagePrompt --> OfflineMessageTaker: "Play leave_message_after_beep + 880Hz beep"
    OfflineMessageTaker --> GoodbyeMessage: "Speech saved -> goodbye"
    OfflineMessageTaker --> GoodbyePlain: "Silence timeout -> goodbye_plain"

    GoodbyeDelivery --> [*]
    GoodbyeMessage --> [*]
    GoodbyePlain --> [*]
    ScamRefusalEnd --> [*]
    SpamEnd --> [*]
```

---

## 3. Closed Questions & Constrained Vocabulary

Every offline prompt asks **exactly one short question** expecting `Yes`/`No` or a single app/topic word:

### Closed Vocabulary Sets
- **`RouteChoice`:**
  - **Delivery:** `delivery`, `order`, `parcel`, `package`, `courier`, `food`, `gate`, `security`, `swiggy`, `zomato`, `amazon`, `flipkart`, `blinkit`, `zepto`, `meesho`, `myntra`, `bigbasket`, `dunzo`, `bluedart`
  - **Personal / Urgent / Message:** `personal`, `family`, `friend`, `urgent`, `important`, `emergency`, `message`, `callback`
  - **Spam / Telemarketing:** `loan`, `credit`, `card`, `insurance`, `offer`, `preapproved`, `policy`, `scheme`
- **`DeliveryApp`:**
  - Primary asked: `swiggy`, `zomato`, `amazon`, `flipkart`, `blinkit`, `zepto`
  - Secondary also recognized: `meesho`, `myntra`, `bigbasket`, `dunzo`, `bluedart`
- **`YesNo`:**
  - **Yes:** `yes`, `yeah`, `yep`, `yup`, `ok`, `okay`, `sure`, `fine`, `right`, `correct`, `done`, `aama`, `sari`
  - **No:** `no`, `nope`, `nah`, `not`, `illa`, `venda`

### Turn Rules (`OfflineDialogManager` v2)
1. **`AskIsDelivery` (initial state):**
   - **App matched** (e.g., `"Swiggy"` alone) -> `ConfirmGateDrop` (`"Thank you for the <App> delivery. Leave the parcel at the gate?"`).
   - **`Yes` or generic `Delivery` word** (or DTMF `1`, if probe confirms in-band) -> `AskDeliveryApp` (`"Which app is it — Swiggy, Zomato, Amazon, Flipkart, Blinkit, or Zepto?"`).
   - **`No` or `Personal`/`Message`** (or DTMF `2`) -> `AskLeaveMessage` (`"Would you like to leave a message?"`) or directly `RecordMessagePrompt` if `"message"` / DTMF `2` was spoken.
   - **Tier-1 Scam** -> `SCAM_REFUSAL` + hangup. **Tier-2 + Request Verb** -> `SCAM_REFUSAL` warning only (no hangup).
   - **Unclear Turn 1** -> `RetryDelivery` (`"Sorry, I missed that. Is this a delivery?"`).
   - **Unclear Turn 2** -> `LEAVE_MESSAGE_AFTER_BEEP` + beep -> `OfflineMessageTaker` (never auto-hangs up on unclear/blank/12 s `MAX_DURATION_CAP` callers).

---

## 4. Fuzzy & Phonetic Domain Matching (`PhoneticDomainMatcher`)

To handle accented English / `8 kHz` narrowband substitutions **before** classification:

1. **Pass 1 — Exact & Regex Homophone Normalization (`OfflineAsrNormalizer`):**
   - Spaced acronyms & multi-word phrases (`"oh tee pea"` -> `otp`, `"you pea eye"` -> `upi`, `"far sell"` / `"parsal"` -> `parcel`, `"sweetie"` -> `swiggy`, `"somato"` -> `zomato`).
2. **Pass 2 — Deterministic Phonetic Key Folding:**
   - Normalize Indian-English consonant/vowel equivalences (`ph`->`f`, `qu`->`k`, `x`->`ks`, `c(+e/i/y)`->`s`, `c`->`k`, `sh`/`ch`->`s`, `zh`->`z`, `th`->`t`, `dh`->`d`, `bh`->`b`, `w`->`v`, collapse repeated consonants, drop non-initial weak vowels).
   - Examples matched: `swigy`/`sweeky` -> `swiggy`; `zometo`/`jomato` -> `zomato`; `septo` -> `zepto`; `delivary`/`dilivery` -> `delivery`.
3. **Pass 3 — Bounded Damerau-Levenshtein Distance & Safety Guards:**
   - Applied only to tokens length `>= 4` (`maxDist = 1` for length `4–6`; `maxDist = 2` restricted strictly to `DeliveryApp` names length `>= 7`) and concatenated bigrams (`"flip cart"` -> `flipkart`, `"blink it"` -> `blinkit`).
   - **Short-acronyms guard:** `otp`, `pin`, `upi`, `kyc`, `cvv` never use fuzzy edit distance; they match strictly on exact token or explicit `OfflineAsrNormalizer` multi-word patterns.
   - **Tie-break guard:** Ambiguous minimum-distance ties across distinct canonical targets return `null`.

### Required False-Positive Exclusion List (30 Ordinary Words That Must Not Match)
Unit tests for `PhoneticDomainMatcher` must assert **no domain/app/scam match** for every word below:
1. `top`
2. `pot`
3. `pen`
4. `pan`
5. `cup`
6. `cap`
7. `cat`
8. `key`
9. `sky`
10. `get`
11. `late`
12. `date`
13. `mate`
14. `rate`
15. `sweet`
16. `swing`
17. `tomato`
18. `potato`
19. `blink`
20. `blank`
21. `flip`
22. `cart`
23. `zone`
24. `zero`
25. `massage`
26. `passage`
27. `partial`
28. `person`
29. `basket`
30. `secure`

---

## 5. Hotword Biasing Scope (`Zipformer-Only` vs `Whisper`)

Inspected `app/libs/sherpa-onnx-static-2.0.3.aar`:
- **`Whisper` path (`OfflineWhisperModelConfig`):** **No in-decoder hotword biasing or `initial_prompt` option exists** in `sherpa-onnx 2.0.3` (`OfflineWhisperModelConfig` exposes only `encoder`, `decoder`, `language`, `task`, `tailPaddings`, `enableTokenTimestamps`, `enableSegmentTimestamps`, `qnnConfig`; `OfflineRecognizerConfig.hotwordsFile` applies only to transducer/CTC models, while `HomophoneReplacerConfig` / `ruleFsts` only run post-decode text replacement).
- **Therefore, decoder hotword biasing in Dialog v2 is `Zipformer-only`** (enabled via `SherpaOnnxSttEngine` with `decodingMethod = "modified_beam_search"`, `maxActivePaths = 4`, `hotwordsScore = 2.0f`, `hotwordsFile = "<modelDir>/hotwords.txt"` using pre-tokenized pieces from `tokens.txt`, `modelingUnit = ""`, zero `<unk>` pieces):
  - `▁SW IG G Y :2.5` (`swiggy`)
  - `▁ Z OM AT O :2.5` (`zomato`)
  - `▁A M A Z ON :2.5` (`amazon`)
  - `▁F LI P K AR T :2.5` (`flipkart`)
  - `▁B LI N K IT :2.5` (`blinkit`)
  - `▁ Z E P T O :2.5` (`zepto`)
  - `▁DE LI VER Y :2.0` (`delivery`)
  - `▁PA R CE L :2.0` (`parcel`)
  - `▁GA TE :2.0` (`gate`)
  - `▁O T P :2.5` (`otp`)
  - `▁PI N :2.0` (`pin`)
  - `▁UP I :2.5` (`upi`)
  - `▁K Y C :2.5` (`kyc`)

---

## 6. Keypad (DTMF) Fallback Specification (`VOICE_DOWNLINK`)

### Mandatory Step 0 — Carrier Feasibility Probe (Before Any Detector Code)
Indian VoLTE networks often signal keypad presses out-of-band (RFC 2833 / SIP INFO) without injecting DTMF audio into the call downlink stream.
1. Record a consented test call on `pine` where the caller presses keys `1`, `2`, `3`, and `9`.
2. Export the `16 kHz` `VOICE_DOWNLINK` WAV temporarily for offline inspection.
3. Measure Goertzel tone energy across the ITU-T frequencies to confirm whether in-band tones actually arrive on `VOICE_DOWNLINK`.
4. **Decision gate:** Implement `DtmfGoertzelDetector` only if real carrier DTMF tones appear in `VOICE_DOWNLINK`.

### Detector Design (Implemented Only If Probe Passes)
- **Windowing:** Fixed `512`-sample (`32 ms` at `16 kHz`, `31.25 Hz` frequency resolution) non-overlapping or `256`-sample-hop windows from `CallAudioCapture`.
- **Target ITU-T Frequencies:** Rows `697`, `770`, `852`, `941` Hz; Cols `1209`, `1336`, `1477`, `1633` Hz.
- **Anti-Speech False-Trigger Guards:**
  1. Window RMS `>= 350.0`.
  2. Top row bin exceeds second-highest row bin by `>= 6 dB` (`4x` power); top col bin exceeds second-highest col bin by `>= 6 dB`.
  3. Row/column twist `|10 * log10(rowPower / colPower)| <= 8.0 dB`.
  4. Tonal concentration `(rowPower + colPower) / totalWindowEnergy >= 0.35`.
  5. Debounce: `>= 2` consecutive matching windows (`~64 ms` tone) before key-down, followed by `>= 1` non-tone window (`>= 32 ms` gap) before re-triggering.
- **Action Mapping:** `1` = Delivery, `2` = Leave message, `3` = Repeat question, `9` = Decline/End call.

---

## 7. Proposed Closed-Question Clip Texts (Text Only — One Question Each, No Audio Generated)

> **No `.wav` files generated yet.** Each prompt identifies Jarvis as an AI assistant where greeting, and asks **one single question**:

| Clip ID | Language | Proposed Spoken Text | When Played |
|---|---|---|---|
| `greeting_closed_en` | English-IN | *"Hello, I am Jarvis, an AI call assistant. Is this a delivery?"* | Call answered (`DEFAULT` / `DELIVERY`) |
| `greeting_closed_tanglish` | Tanglish | *"வணக்கம், நான் ஜார்விஸ் AI call assistant. இது delivery-ஆ?"* | Call answered (`TANGLISH`) |
| `ask_delivery_app_en` | English-IN | *"Which app is it — Swiggy, Zomato, Amazon, Flipkart, Blinkit, or Zepto?"* | Caller answered `Yes` / generic `delivery` |
| `ask_delivery_app_tanglish` | Tanglish | *"இது எந்த app — Swiggy, Zomato, Amazon, Flipkart, Blinkit, இல்லைனா Zepto?"* | Generic delivery (`TANGLISH`) |
| `confirm_gate_drop_en` | English-IN | *"Please leave the parcel at the gate. Is that okay?"* | Generic delivery / `ConfirmGateDrop` |
| `confirm_gate_drop_tanglish` | Tanglish | *"Parcel-ஐ gate-ல வச்சிடுங்க. சரியா?"* | Generic delivery (`TANGLISH`) |
| `ask_leave_message_en` | English-IN | *"Would you like to leave a message?"* | Caller answered `No` to delivery |
| `ask_leave_message_tanglish` | Tanglish | *"Message ஏதாவது சொல்லணுமா?"* | Caller answered `No` (`TANGLISH`) |
| `closed_retry_en` | English-IN | *"Sorry, I missed that. Is this a delivery?"* | Unclear Turn 1 |
| `closed_retry_tanglish` | Tanglish | *"Sorry, சரியா கேக்கல. இது delivery-ஆ?"* | Unclear Turn 1 (`TANGLISH`) |

*(Existing terminal/handoff clips — `leave_message_after_beep_*`, `delivery_<brand>_*`, `goodbye_*`, `goodbye_plain_*`, `scam_refusal_*` — remain as defined in [offline-reply-bank.md](file:///C:/JarvisCallAssistant/docs/offline-reply-bank.md).)*
