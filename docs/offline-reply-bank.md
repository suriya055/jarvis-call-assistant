# Jarvis Offline Reply Bank (Text-Only Spec — Awaiting Approval Before Audio Generation)

> **Status:** Text proposal only — **no `.wav` files have been generated yet**. Tanglish phrasing requires owner review before running Gemini TTS.
> **APK Policy:** Accepted release APK size is **~17.2 MB** (prior 10 MB cap retired); the 43.6 MB Sherpa STT model remains outside the APK in `filesDir/stt_models/`.

---

## 1. Dialog States & Clip Mapping

| State / Trigger | `PromptKind` | Behavior / End Rule | Existing or Proposed |
|---|---|---|---|
| Call answered (`Offline AI` / `Offline Message Only`) | `GREETING` (`default`, `delivery`, `in_meeting`, `anti_spam`) | Greets caller; waits for speech | **Existing** (12 clips: EN/TA/Tanglish) |
| Silence (`8 s` / idle) | `STILL_THERE` | Prompts caller once | **Existing** (3 clips: EN/TA/Tanglish) |
| Unclear / blank / `UNKNOWN` Turn 1 | `PLEASE_REPEAT` | Asks caller to repeat; never hangs up | **Proposed** (EN + Tanglish) |
| Unclear / blank / `UNKNOWN` Turn 2 | `DID_NOT_UNDERSTAND` | Asks for name & reason simply; never hangs up | **Proposed** (EN + Tanglish) |
| Unclear / blank / `UNKNOWN` Turn 3 | `LEAVE_MESSAGE_AFTER_BEEP` + **Beep Tone** | Hands off to `OfflineMessageTaker` (max 90 s rec) | **Proposed** (EN + Tanglish + synthesized 880 Hz tone) |
| Optional processing / transition pause | `ONE_MOMENT` | Brief neutral acknowledgement filler | **Proposed** (EN + Tanglish) |
| Recognized Delivery / Known App (10 brands) | `DELIVERY_<BRAND>` | Full-sentence instruction (gate/security); caller silence hangup | **Proposed** (10 brands × 2 langs = 20 clips) |
| Tier-1 Scam OR Offline Tier-2 + Request Verb | `SCAM_REFUSAL` | Tier-1 hangs up; Tier-2+verb warns only (no hangup) | **Existing** (3 clips) |
| Message saved (`OfflineMessageTaker` / known turn) | `GOODBYE` | Only used after message/details actually saved | **Existing** (3 clips) |
| No message left after silence / Spam refusal | `GOODBYE_PLAIN` | Neutral close without forwarding promise | **Existing** (3 clips) |
| Cloud failure / fallback | `CALL_BACK_LATER` | Emergency/cloud failure fallback | **Existing** (3 clips) |

---

## 2. Core New Prompt Texts (EN-IN & Tanglish — No Promise Unless Recorded)

Rules enforced: plain natural wording, **no** mention of `"operating offline"`, **no** promise to forward a message before one is actually recorded.

| Prompt Key | Language | Proposed Spoken Text |
|---|---|---|
| `please_repeat_en` | English-IN | *"Sorry, I missed that. Could you please say it again?"* |
| `please_repeat_tanglish` | Tanglish | *"Sorry, சரியா கேக்கல. மறுபடியும் ஒரு தடவை சொல்லுங்க."* |
| `did_not_understand_en` | English-IN | *"Sorry, I did not understand. Please tell me your name and why you are calling."* |
| `did_not_understand_tanglish` | Tanglish | *"Sorry, எனக்கு புரியல. உங்க பேரும் எதுக்காக call பண்ணீங்கன்னும் சொல்லுங்க."* |
| `leave_message_after_beep_en` | English-IN | *"Sorry, I could not follow that. Please leave your message after the beep."* |
| `leave_message_after_beep_tanglish` | Tanglish | *"Sorry, சரியா புரியல. Beep சத்தத்துக்கு அப்புறம் உங்க message-ஐ சொல்லுங்க."* |
| `one_moment_en` | English-IN | *"One moment please."* |
| `one_moment_tanglish` | Tanglish | *"ஒரு நிமிஷம் இருங்க."* |
| `beep_tone` | Synthesized PCM | `880 Hz` sine wave, `350 ms`, `amplitude = 5000` (preceded by `160 ms` silence gap; generated in code via `WavCodec.generateSineTone16k`, 0 asset bytes) |

---

## 3. Per-App Full-Sentence Delivery Clips (10 Brands × EN-IN + Tanglish = 20 Clips)

| App / Brand | File Slug | English-IN Full Sentence | Tanglish Full Sentence |
|---|---|---|---|
| **Swiggy** | `delivery_swiggy` | *"Thank you for the Swiggy delivery. Please leave the parcel at the gate or with security."* | *"Swiggy delivery-க்கு நன்றி. Parcel-ஐ gate-ல இல்லாட்டி security கிட்ட வச்சிடுங்க."* |
| **Zomato** | `delivery_zomato` | *"Thank you for the Zomato order. Please leave it at the gate or with security."* | *"Zomato order-க்கு நன்றி. Gate-ல இல்லாட்டி security கிட்ட கொடுத்துட்டுப் போங்க."* |
| **Amazon** | `delivery_amazon` | *"Thank you for the Amazon delivery. Please leave the package at the gate or with security."* | *"Amazon parcel-க்கு நன்றி. Package-ஐ gate-ல இல்லாட்டி security கிட்ட வச்சிடுங்க."* |
| **Flipkart** | `delivery_flipkart` | *"Thank you for the Flipkart delivery. Please leave the package at the gate or with security."* | *"Flipkart delivery-க்கு நன்றி. Parcel-ஐ gate-ல இல்லாட்டி security கிட்ட வச்சிடுங்க."* |
| **Blinkit** | `delivery_blinkit` | *"Thank you for the Blinkit order. Please leave the bag at the gate or with security."* | *"Blinkit order-க்கு நன்றி. Bag-ஐ gate-ல இல்லாட்டி security கிட்ட வச்சிடுங்க."* |
| **Zepto** | `delivery_zepto` | *"Thank you for the Zepto delivery. Please leave the order at the gate or with security."* | *"Zepto delivery-க்கு நன்றி. Order-ஐ gate-ல இல்லாட்டி security கிட்ட வச்சிடுங்க."* |
| **Meesho** | `delivery_meesho` | *"Thank you for the Meesho delivery. Please leave the parcel at the gate or with security."* | *"Meesho parcel-க்கு நன்றி. Parcel-ஐ gate-ல இல்லாட்டி security கிட்ட வச்சிடுங்க."* |
| **Myntra** | `delivery_myntra` | *"Thank you for the Myntra delivery. Please leave the parcel at the gate or with security."* | *"Myntra delivery-க்கு நன்றி. Parcel-ஐ gate-ல இல்லாட்டி security கிட்ட வச்சிடுங்க."* |
| **BigBasket** | `delivery_bigbasket` | *"Thank you for the BigBasket delivery. Please leave the bags at the gate or with security."* | *"BigBasket delivery-க்கு நன்றி. Bags-ஐ gate-ல இல்லாட்டி security கிட்ட வச்சிடுங்க."* |
| **Dunzo** | `delivery_dunzo` | *"Thank you for the Dunzo delivery. Please leave the package at the gate or with security."* | *"Dunzo delivery-க்கு நன்றி. Package-ஐ gate-ல இல்லாட்டி security கிட்ட வச்சிடுங்க."* |

---

## 4. Clip Counts & Storage Size Comparison (`8 kHz` vs `16 kHz`)

Baseline measured on the existing **27** pre-rendered WAVs in `app/src/main/assets/greetings/`:
- Existing count: **`27` WAVs** (`16 kHz` mono 16-bit PCM = `32,000 B/s` + `44 B` WAV header) = **`5,267,598` bytes (~`5.02 MiB`)**, mean **`195,096` bytes (~`6.1 s`)** per clip.

New clips proposed in Sections 2 & 3 (English-IN + Tanglish only; beep tone is code-generated `0 B`):
- **Core new prompts:** `4` intents × `2` languages = **`8` clips** (avg ~`2.8 s` each).
- **Per-app delivery clips:** `10` brands × `2` languages = **`20` clips** (avg ~`4.2 s` each).
- **New clips subtotal:** **`28` new clips** (~`106.4 s` total speech, avg `3.8 s` / clip).
- **Combined asset bank (`27` existing + `28` new):** **`55` WAVs**.

| Format Option | Byte Rate | 28 New Clips (Uncompressed) | Full 55-Clip Bank (Uncompressed) | Audio / Engineering Tradeoff |
|---|---|---|---|---|
| **`16 kHz` mono PCM16 (Recommended)** | `32,000 B/s` | **~`3.41 MB`** | **~`8.68 MB`** | Matches `AudioTrack` / Port 12 `16000 Hz` HAL path natively (zero resampling overhead, clearer `s/sh/f/k` consonants over downlink). Fits easily inside retired-10 MB APK policy (~`20.6 MB` total raw or ~`18.5 MB` deflated). |
| **`8 kHz` mono PCM16 (Compact option)** | `16,000 B/s` | **~`1.70 MB`** | **~`4.34 MB`** | Saves `50%` asset footprint (~`4.3 MB` savings overall), still matches narrowband PSTN voice bandwidth, requires cheap `AudioResampler` 8k -> 16k upsampling before `CallAudioPlayer`. |

---

## 5. Voice Plan (Single Unified Voice for English-IN & Tanglish)

Today [generate_greetings.py](file:///C:/JarvisCallAssistant/scripts/generate_greetings.py#L26-L27) splits voices (`Charon` for English, `Kore` for Tamil/Tanglish), which causes an abrupt speaker switch whenever `AUTO` language flips between greeting and reply.

- **Recommendation:** Pick **one single Gemini prebuilt voice** (`gemini-2.5-flash-preview-tts`) for **both** English-IN and Tanglish across all `55` clips so the caller always hears one consistent persona.
- **Proposed Listening Test (before regenerating all clips):**
  1. Generate **only 2 test clips** (`greeting_default_en` + `greeting_delivery_tanglish`, or `please_repeat_tanglish`) for **3 candidate voices**:
     - **`Kore`** (warm neutral female — already handles Tamil + Tanglish script/pronunciation naturally in current assets)
     - **`Charon`** (deep male voice — test how naturally it handles mixed Tamil words inside Tanglish)
     - **`Puck`** or **`Aoede`** (clear conversational tone — test Indian-English + Tanglish pronunciation clarity)
  2. Play the `6` sample `.wav` files directly on `pine` (`Play Dump Locally` / media player or `AudioLab`) and over one consented cellular earpiece test to pick the single clearest voice on Redmi 7A's `8 kHz`–`16 kHz` cellular codec.
  3. Only after you pick the winner and approve the Tanglish text lines above, regenerate the bank cleanly.
