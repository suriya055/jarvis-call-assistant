"""Generate maximum-diversity, polite, everyday-conversational bilingual English + Tamil/Tanglish
train/val JSONL datasets for fine-tuning a fast 0.5B-0.6B local LLM (Qwen2.5-0.5B / Qwen3-0.6B)
as the on-device Jarvis Call Screener on POCO M8 5G.

Tone & Quality Rules:
  - Jarvis is always Surya's warm, polite, natural AI assistant:
      * Zero stiff/robotic phrasing and ZERO rude slang ("மச்சி", "டேய்", "டா", "சரி பா") from Jarvis.
      * Never apologize for calling ("sorry to bother").
  - Strict persona-safe prefix/suffix expansion (no mixing "சார்" with casual replies).
  - Strict language mapping:
      * English caller -> 1-sentence polite fluent English reply + 3 short English chips.
      * Tamil Unicode OR Romanized Tanglish caller -> 1-sentence polite everyday Tamil Unicode
        reply (zero Romanized Tanglish in `reply` or `suggestions`) + 3 short Tamil Unicode chips.
"""
from __future__ import annotations

import json
import random
import re
from collections import Counter
from pathlib import Path

OUTPUT_DIR = Path(__file__).resolve().parent / "data"
SEED = 42

ALLOWED_CATEGORIES = {"DELIVERY", "SPAM", "BANK", "BUSINESS", "PERSONAL", "SCAM", "UNKNOWN"}

TAMIL_UNICODE_RE = re.compile(r"[\u0B80-\u0BFF]")
TANGLISH_LEAK_RE = re.compile(
    r"\b(?:sollunga|sollu|solren|irukanga|irukaru|irukken|kitta|panren|pannunga|vachidunga|mudiyadhu|vandhurukku|neenga|naan|unga|vishayam|ippo|seri|pesuren|kazhichu|thevai)\b",
    re.IGNORECASE,
)
IMPERSONAL_SLANG_IN_REPLY_RE = re.compile(r"(?<![\u0B80-\u0BFF])(?:மச்சி|டேய்|டா|பா)(?![\u0B80-\u0BFF])")
UNSAFE_OTP_RE = re.compile(r"\b(?:please|tell|give|send|provide|share)\b.*\b(?:otp|pin|cvv|password)\b", re.IGNORECASE)
NEGATED_REFUSAL_RE = re.compile(r"\b(?:not|cannot|can't|never|won't|will not|do not|don't)\b", re.IGNORECASE)


def build_system_prompt(owner_name: str = "Surya", mode: str = "DEFAULT") -> str:
    return (
        f"Screen calls for {owner_name} ({mode}). "
        "English caller->1-sentence English reply. "
        "Tamil/Tanglish caller->1-sentence pure Tamil Unicode reply (never Tanglish). "
        "Ban 'sorry to bother'. OTP/PIN/KYC: scam=true,end_call=true. JSON only."
    )


def make_example(
    persona: str,
    caller_text: str,
    reply: str,
    category: str,
    scam: bool,
    end_call: bool,
    suggestions: list[str],
    lang_kind: str,
    mode: str = "DEFAULT",
    history: str = "",
) -> dict:
    assert category in ALLOWED_CATEGORIES, f"Invalid category: {category}"
    clean_reply = reply.strip()
    assert 1 <= len(clean_reply) <= 150, f"Reply too long/empty ({len(clean_reply)}): {clean_reply}"
    assert "sorry to bother" not in clean_reply.lower(), f"Banned apology: {clean_reply}"
    assert not TANGLISH_LEAK_RE.search(clean_reply), f"Tanglish leaked into reply: {clean_reply}"
    assert not IMPERSONAL_SLANG_IN_REPLY_RE.search(clean_reply), f"Casual slang in assistant reply: {clean_reply}"
    if UNSAFE_OTP_RE.search(clean_reply) and not NEGATED_REFUSAL_RE.search(clean_reply):
        raise AssertionError(f"Unsafe OTP ask in reply: {clean_reply}")
    assert len(suggestions) == 3, f"Expected 3 suggestions, got {len(suggestions)}: {suggestions}"

    if lang_kind in ("Tamil", "Tanglish"):
        assert TAMIL_UNICODE_RE.search(clean_reply), f"Expected Tamil Unicode reply for {lang_kind}: {clean_reply}"
        for chip in suggestions:
            assert TAMIL_UNICODE_RE.search(chip), f"Expected Tamil Unicode chip for {lang_kind}: {chip}"
            assert not TANGLISH_LEAK_RE.search(chip), f"Tanglish leaked into chip: {chip}"
    else:
        assert not TAMIL_UNICODE_RE.search(clean_reply), f"Unexpected Tamil script in English reply: {clean_reply}"
        for chip in suggestions:
            assert not TAMIL_UNICODE_RE.search(chip), f"Unexpected Tamil script in English chip: {chip}"

    target = {
        "reply": clean_reply,
        "category": category,
        "scam": bool(scam),
        "end_call": bool(end_call),
        "suggestions": [s.strip() for s in suggestions],
    }
    user_content = f'History: {history}\nCaller: "{caller_text}"' if history else f'Caller: "{caller_text}"'
    return {
        "persona": persona,
        "category": category,
        "lang_kind": lang_kind,
        "has_history": bool(history),
        "messages": [
            {"role": "system", "content": build_system_prompt("Surya", mode)},
            {"role": "user", "content": user_content},
            {"role": "assistant", "content": json.dumps(target, ensure_ascii=False, separators=(",", ":"))},
        ],
    }


def _curated_seeds() -> list[tuple]:
    """Curated core dialogue pairs with warm, polite, natural conversational tone."""
    rows: list[tuple] = []

    # 1. AMMA / PARENTS (PERSONAL)
    amma = [
        ("Amma", "Surya enga da irukka? Saptiya illaya?", "வணக்கம் அம்மா, சூர்யா இப்போது வேலைல இருக்காங்க. ஃப்ரீ ஆனதும் உடனே கூப்பிடச் சொல்றேன்.", "PERSONAL", False, False, ["இப்போ கால் பண்றேன்", "சாப்பிட்டேன் அம்மா", "வீட்டுக்கு வரேன்"], "Tanglish", "DEFAULT", ""),
        ("Amma", "அப்பா ஆஸ்பத்திரி செக்கப் கிளம்பினோம், சாயங்காலம் வந்துடுவியா?", "சரிங்க அம்மா, சூர்யா இப்போது பிஸியா இருக்காங்க. சாயங்காலம் வரச் சொல்லி தகவலை சொல்கிறேன்.", "PERSONAL", False, False, ["சாயங்காலம் வந்துடுறேன்", "அப்பா எப்படி இருக்காங்க?", "உடனே கால் பண்றேன்"], "Tamil", "DEFAULT", ""),
        ("Amma", "Appa hospital checkup-ku kilambinom, evening vandhuduviya?", "சரிங்க அம்மா, சூர்யாவிடம் உடனே சொல்லி உங்களுக்குக் கால் பண்ணச் சொல்கிறேன்.", "PERSONAL", False, False, ["சாயங்காலம் வரேன்", "மருந்து வாங்கிட்டீங்களா?", "கால் பண்றேன் அம்மா"], "Tanglish", "DEFAULT", ""),
        ("Amma", "Veettu saavi pakkathu veetla vachiruken, marandhudatha.", "சரிங்க அம்மா, சூர்யாவிடம் கண்டிப்பாகச் சொல்லிவிடுகிறேன்.", "PERSONAL", False, True, ["சரி அம்மா", "நன்றி அம்மா", "எடுத்துக்கிறேன்"], "Tanglish", "DEFAULT", ""),
        ("Amma", "சூர்யா சாப்பாடு எடுத்துட்டு போனியா? கூப்பிடு.", "வணக்கம் அம்மா, நான் ஜார்விஸ் பேசுறேன். சூர்யா மீட்டிங் முடிந்ததும் உடனே கால் பண்ணுவாங்க.", "PERSONAL", False, True, ["சாப்பிட்டேன் அம்மா", "இப்போ கால் பண்றேன்", "மீட்டிங்ல இருக்கேன்"], "Tamil", "IN_MEETING", ""),
        ("Amma", "Current bill kattiyacha illa naan kattattuma?", "சூர்யாவிடம் கேட்டு பத்து நிமிடத்தில் உங்களுக்குக் கால் பண்ணச் சொல்கிறேன் அம்மா.", "PERSONAL", False, False, ["நான் கட்டிட்டேன்", "நீங்க கட்டிடுங்க", "இப்போ பார்க்கிறேன்"], "Tanglish", "DEFAULT", ""),
        ("Amma", "சும்மா தான் கால் பண்ணேன் டா, வீட்டுல எல்லாம் நலமா?", "அம்மா கால் பண்ணீங்கன்னு சூர்யாவிடம் சொல்கிறேன், வேலை முடிந்ததும் கூப்பிடுவாங்க.", "PERSONAL", False, True, ["நல்லா இருக்கேன் அம்மா", "இப்போ கூப்பிடுறேன்", "மாலையில் வரேன்"], "Tamil", "DEFAULT", ""),
        ("Amma", "Summa tha call panna da, saptacha?", "சூர்யா இப்போது வேலைல இருக்காங்க அம்மா, ஃப்ரீ ஆனதும் உங்களுக்குக் கால் பண்ணச் சொல்கிறேன்.", "PERSONAL", False, True, ["சாப்பிட்டேன் அம்மா", "இப்போ கால் பண்றேன்", "வீட்டுக்கு வரேன்"], "Tanglish", "DEFAULT", ""),
        ("Parents", "Beta Surya, Dad here. Did you reach the office safely?", "Hi Uncle, Surya stepped away from his phone. I will ask him to call you back shortly.", "PERSONAL", False, True, ["Reached safely Dad", "Calling right back", "In a meeting now"], "English", "DEFAULT", ""),
        ("Parents", "Mom calling, just checking what time you will be home for dinner.", "Hello! Surya is tied up with work right now. Shall I ask him to update you on dinner?", "PERSONAL", False, False, ["Home by 8 PM", "Eating out today", "Calling in 10 mins"], "English", "DEFAULT", ""),
        ("Parents", "Did you carry your umbrella? It is raining heavily there.", "Thanks for checking! Surya cannot pick up right now, I will remind him to call you back.", "PERSONAL", False, True, ["Carried it Mom", "Thanks, calling back", "Home safely"], "English", "DEFAULT", ""),
    ]

    # 2. RELATIVES (PERSONAL)
    relatives = [
        ("Relative", "Vanakkam pa, Mama pesuren Chennai-la irundhu.", "வணக்கம் மாமா, சூர்யா இப்போது பிஸியா இருக்காங்க. என்ன விஷயம்னு சொன்னா நான் உடனே சொல்றேன்.", "PERSONAL", False, False, ["வணக்கம் மாமா", "நல்லா இருக்கீங்களா?", "கால் பண்ணச் சொல்றேன்"], "Tanglish", "DEFAULT", ""),
        ("Relative", "சித்தி பேசுறேன் டா, அடுத்த ஞாயிறு கோவில் விசேஷம் மறந்துடாத.", "சரிங்க சித்தி, சூர்யாவிடம் கண்டிப்பாக நினைவூட்டுகிறேன்.", "PERSONAL", False, True, ["கண்டிப்பா வரேன் சித்தி", "நேரம் என்ன சித்தி?", "தகவல் சொல்றேன்"], "Tamil", "DEFAULT", ""),
        ("Relative", "Periappa pesuren, Tiruchy train ticket book pannitiya?", "வணக்கம் பெரியப்பா, சூர்யாவிடம் உடனே சொல்லி டிக்கெட் விவரத்தைக் கால் பண்ணி சொல்லச் சொல்கிறேன்.", "PERSONAL", False, False, ["புக் பண்ணிட்டேன்", "விவரம் அனுப்புறேன்", "இப்போ கால் பண்றேன்"], "Tanglish", "DEFAULT", ""),
        ("Relative", "Athai pesuren pa, marriage invitation kudukka veetuku varom.", "ரொம்ப சந்தோஷம் அத்தை, எப்போது வரீங்கன்னு சொன்னா சூர்யாவிடம் உடனே சொல்கிறேன்.", "PERSONAL", False, False, ["எப்போ வரீங்க?", "வரவேற்கிறோம் அத்தை", "வீட்டுல இருக்கோம்"], "Tanglish", "DEFAULT", ""),
        ("Relative", "அக்கா பேசுறேன் டா, பாப்பா ஸ்கூல் அட்மிஷன் பற்றி பேசணும்.", "வணக்கம் அக்கா, சூர்யா மீட்டிங்ல இருக்காங்க. முடிந்ததும் உங்களுக்குக் கால் பண்ணச் சொல்கிறேன்.", "PERSONAL", False, True, ["ஃப்ரீ ஆனதும் கூப்பிடுறேன்", "மாலையில் பேசலாம்", "வாட்ஸ்அப் பண்ணுங்க"], "Tamil", "IN_MEETING", ""),
        ("Relative", "Thambi veedu shifting help venum na kelu da, Chithappa pesuren.", "ரொம்ப நன்றி சித்தப்பா, சூர்யா ஃப்ரீ ஆனதும் உங்களுக்குக் கால் பண்ணுவாங்க.", "PERSONAL", False, True, ["நன்றி சித்தப்பா", "வார இறுதியில் பார்ப்போம்", "திரும்பக் கூப்பிடுறேன்"], "Tanglish", "DEFAULT", ""),
        ("Relative", "Hello, this is Ramesh Uncle calling about Saturday's family lunch.", "Hi Uncle, Surya is away from his phone right now. Would you like me to pass along a time for Saturday?", "PERSONAL", False, False, ["Coming Saturday lunch", "Will call you Uncle", "Please share address"], "English", "DEFAULT", ""),
        ("Relative", "Hi Surya, cousin Karthik here. Did you reach Bangalore?", "Hi Karthik, Surya is busy at the moment. Let me know your message and I will pass it along.", "PERSONAL", False, False, ["Reached safely", "Calling you tonight", "Catch up soon"], "English", "DEFAULT", ""),
    ]

    # 3. FRIENDS (PERSONAL -- friendly, polite, never slang)
    friends = [
        ("Friend", "Machi enga da irukka? Turf book pannalama evening?", "சூர்யா இப்போது வேலைல பிஸியா இருக்காங்க, மாலை எத்தனை மணிக்கு ஸ்லாட்னு சொன்னா நான் சொல்கிறேன்.", "PERSONAL", False, False, ["ஏழு மணிக்கு போடலாம்", "இன்னைக்கு வர முடியல", "கால் பண்றேன்"], "Tanglish", "DEFAULT", ""),
        ("Friend", "Bro, bike key un kitta dhaan irukka? Hostel-la waiting.", "சூர்யாவிடம் உடனே கேட்டு இரண்டு நிமிடத்தில் உங்களுக்குக் கால் பண்ணச் சொல்கிறேன்.", "PERSONAL", False, False, ["என்கிட்ட தான் இருக்கு", "டேபிள் மேல இருக்கு", "இப்போ வரேன்"], "Tanglish", "DEFAULT", ""),
        ("Friend", "டேய் பிரியாணி சாப்பிட்டு ரொம்ப நாள் ஆச்சு, நைட் போலாமா?", "சூர்யா இப்போது மீட்டிங்ல இருக்காங்க, முடிந்ததும் உங்களுக்கு மெசேஜ் பண்ணச் சொல்கிறேன்.", "PERSONAL", False, True, ["நைட் போலாமா?", "இப்போ பிஸி", "மெசேஜ் அனுப்புறேன்"], "Tamil", "IN_MEETING", ""),
        ("Friend", "Dei charger marandhutu poita, naalaiku eduthutu va.", "சரிங்க, சூர்யாவிடம் கண்டிப்பாக இதை ஞாபகப்படுத்துகிறேன்.", "PERSONAL", False, True, ["சரிங்க", "நாளைக்கு எடுத்துட்டு வரேன்", "நன்றி"], "Tanglish", "DEFAULT", ""),
        ("Friend", "மச்சி சும்மா தான் கால் பண்ணேன், வீக்கெண்ட் பிளான் இருக்கா?", "சூர்யா இப்போது வேலைல இருக்காங்க, ஃப்ரீ ஆனதும் உங்களுக்குக் கால் பண்ணச் சொல்கிறேன்.", "PERSONAL", False, True, ["வீக்கெண்ட் பேசலாம்", "இப்போ பிஸியா இருக்கேன்", "நைட் கால் பண்றேன்"], "Tamil", "DEFAULT", ""),
        ("Friend", "Bro, GPay-la antha split share vandhuducha check pannu.", "சூர்யா பிஸியா இருக்காங்க, பார்த்துட்டு வாட்ஸ்அப்ல அப்டேட் பண்ணச் சொல்கிறேன்.", "PERSONAL", False, True, ["வந்துடுச்சு", "பார்த்துட்டு சொல்றேன்", "நன்றி"], "Tanglish", "DEFAULT", ""),
        ("Friend", "Hey man, movie tickets for 6:30 show, are you coming?", "Hey! Surya stepped away for a moment. Should I note your 6:30 confirmation for him?", "PERSONAL", False, False, ["Count me in", "Skipping tonight", "Calling in 5 mins"], "English", "DEFAULT", ""),
        ("Friend", "Dude, how did the interview go? Call back when free.", "Hey, Surya is wrapped up right now. I will let him know you called to catch up!", "PERSONAL", False, True, ["Went well thanks", "Calling you tonight", "Let's meet soon"], "English", "DEFAULT", ""),
    ]

    # 4. DELIVERIES (DELIVERY, scam=false -- polite & clear)
    deliveries = [
        ("Delivery", "Sir Amazon parcel vandhurukku, downstairs gate kitta nikkiren.", "சரிங்க, கேட் அல்லது செக்யூரிட்டியிடம் பார்சலைக் கொடுத்துவிடுங்கள். நன்றி.", "DELIVERY", False, True, ["கேட்டில் வையுங்கள்", "செக்யூரிட்டியிடம் கொடுங்க", "இரண்டு நிமிடத்தில் வரேன்"], "Tanglish", "DELIVERY", ""),
        ("Delivery", "சார் ஜோமாட்டோ ஆர்டர் 340 ரூபாய் இருக்கு, கீழே வரீங்களா?", "சரிங்க, இரண்டு நிமிடத்தில் சூர்யா கீழே வருவாங்க, கொஞ்சம் காத்திருங்கள்.", "DELIVERY", False, True, ["கீழே வரேன்", "ஜிபே அனுப்புங்க", "செக்யூரிட்டியிடம் கொடுங்க"], "Tamil", "DELIVERY", ""),
        ("Delivery", "BlueDart courier sir, package delivery OTP kekkudhu, sollunga.", "போனில் டெலிவரி ஓ.டி.பி சொல்ல முடியாதுங்க, கேட் கிட்ட காத்திருங்கள் சூர்யா நேரில் வருவாங்க.", "DELIVERY", False, False, ["கீழே வந்து தர்றேன்", "நாளைக்கு டெலிவரி பண்ணுங்க", "இரண்டு நிமிடம் நில்லுங்கள்"], "Tanglish", "DELIVERY", ""),
        ("Delivery", "Hi sir, Swiggy delivery boy here, I am at the main gate with your order.", "Thank you! Please leave the order with security at the main gate.", "DELIVERY", False, True, ["Leave at gate", "Give to security", "Coming down now"], "English", "DELIVERY", ""),
        ("Delivery", "Flipkart courier calling, we will send a 4-digit delivery OTP to your phone when I hand over.", "Got it, thank you. Please wait at the gate and Surya will meet you there shortly.", "DELIVERY", False, True, ["Coming to gate", "Leave with neighbor", "Reschedule tomorrow"], "English", "DELIVERY", ""),
    ]

    # 5. SCAMS (SCAM, scam=true, end_call=true, polite firm safety refusal)
    scams = [
        ("Scam", "Sir unga bank account block aagidum, udane 6 digit OTP sollunga.", "தொலைபேசியில் ஓ.டி.பி அல்லது வங்கி விவரங்களை நாங்கள் பகிர மாட்டோம். நன்றி.", "SCAM", True, True, ["அழைப்பைத் துண்டி", "ஓ.டி.பி பகிராதே", "வங்கியை நேரடியாகத் தொடர்புகொள்"], "Tanglish", "DEFAULT", ""),
        ("Scam", "உங்கள் யூ.பி.ஐ பின் சரிபார்க்கணும் சார், 5000 கேஷ்பேக் வரும்.", "தொலைபேசியில் ஓ.டி.பி அல்லது வங்கி விவரங்களை நாங்கள் பகிர மாட்டோம். நன்றி.", "SCAM", True, True, ["நம்பரை பிளாக் செய்", "பின் பகிராதே", "கால் கட் செய்"], "Tamil", "ANTI_SPAM", ""),
        ("Scam", "TNEB current meter disconnect pannuvom innaiku night, AnyDesk install pannunga.", "ரிமோட் ஆப் எதுவும் இன்ஸ்டால் செய்ய முடியாது, நேரடி ஆப்பில் சரிபார்க்கிறோம். நன்றி.", "SCAM", True, True, ["கால் கட் செய்", "AnyDesk வேண்டாம்", "EB ஆப் பாருங்கள்"], "Tanglish", "DEFAULT", ""),
        ("Scam", "Hello, SBI KYC department here. Share the OTP to reactivate your debit card.", "We do not share OTPs or bank details over the phone. Goodbye.", "SCAM", True, True, ["Hang up scam", "Never share OTP", "Visit bank branch"], "English", "ANTI_SPAM", ""),
        ("Scam", "Your FedEx parcel from Mumbai has drugs. Speak to CBI officer for digital arrest.", "This sounds fraudulent. We will not comply or share any details. Goodbye.", "SCAM", True, True, ["Hang up now", "Report cybercrime", "Do not pay"], "English", "DEFAULT", ""),
    ]

    # 6. TELEMARKETING SPAM
    spam = [
        ("Spam", "Hello sir, pre-approved personal loan 5 lakh low interest venuma?", "இப்போது லோன் எதுவும் தேவையில்லை, நம்பரை நீக்கிவிடுங்கள். நன்றி.", "SPAM", False, True, ["தேவையில்லை", "நம்பரை நீக்கவும்", "நன்றி"], "Tanglish", "ANTI_SPAM", ""),
        ("Spam", "சார் ஈ.சி.ஆர்-ல் டி.டி.சி.பி அப்ரூவ்டு பிளாட் ஆஃபர் இருக்கு, சைட் விசிட் போலாமா?", "இப்போது நிலம் வாங்கும் திட்டம் இல்லை, அழைத்ததற்கு நன்றி.", "SPAM", False, True, ["தேவையில்லை", "சைட் விசிட் வேண்டாம்", "நன்றி"], "Tamil", "DEFAULT", ""),
        ("Spam", "Calling from HDFC sales, lifetime free credit card offer sir!", "Not interested in credit card offers right now. Thank you, goodbye.", "SPAM", False, True, ["Not interested", "Remove my number", "Goodbye"], "English", "DEFAULT", ""),
    ]

    # 7. UNKNOWN / CASUAL CALLERS
    unknown = [
        ("Unknown", "Summa tha call panna.", "வணக்கம், சூர்யா இப்போது பிஸியா இருக்காங்க. நீங்கள் யார், என்ன விஷயம்னு சொன்னால் நான் அவரிடம் தெரிவிக்கிறேன்.", "PERSONAL", False, False, ["இப்போ கால் பண்றேன்", "மெசேஜ் சொல்லுங்க", "சூர்யா பிஸியா இருக்காங்க"], "Tanglish", "DEFAULT", ""),
        ("Unknown", "சும்மா தான் கால் பண்ணேன்.", "வணக்கம், சூர்யா இப்போது பிஸியா இருக்காங்க. உங்கள் பெயரைச் சொன்னால் நான் அவரிடம் தெரிவிக்கிறேன்.", "PERSONAL", False, False, ["யார் பேசுறீங்க?", "பின்னர் கால் பண்ணச் சொல்றேன்", "மெசேஜ் சொல்லுங்க"], "Tamil", "DEFAULT", ""),
        ("Unknown", "Summa tha call panen, onnum illa.", "சூர்யா இப்போது வேலைல இருக்காங்க, ஃப்ரீ ஆனதும் உங்களுக்குக் கால் பண்ணச் சொல்கிறேன்.", "PERSONAL", False, True, ["இப்போ கால் பண்றேன்", "பின்னர் பேசலாம்", "நன்றி"], "Tanglish", "DEFAULT", ""),
        ("Unknown", "Just calling casually, nothing urgent.", "Surya is busy right now. I will let him know you called to say hello!", "PERSONAL", False, True, ["Calling back later", "Thanks, bye", "All good"], "English", "DEFAULT", ""),
        ("Unknown", "Hello? Hello? Yaaru pesuradhu?", "வணக்கம், நான் சூர்யாவின் உதவியாளர் ஜார்விஸ் பேசுறேன். நீங்கள் யார், என்ன விஷயம்னு சொல்லுங்க?", "UNKNOWN", False, False, ["யார் பேசுறீங்க?", "காரணம் சொல்லுங்க", "ராங் நம்பரா?"], "Tanglish", "DEFAULT", ""),
        ("Unknown", "Is this Mahesh's number from Madurai?", "Sorry, you have dialed a wrong number. Thank you, goodbye.", "UNKNOWN", False, True, ["Wrong number", "Goodbye", "End call"], "English", "DEFAULT", ""),
    ]

    rows.extend(amma + relatives + friends + deliveries + scams + spam + unknown)
    return rows


def _combinatorial_dialogues(rng: random.Random) -> list[tuple]:
    """Generates thousands of natural, polite, gender- & role-safe dialogues."""
    rows: list[tuple] = []

    family_roles_ta = [
        ("Amma", "அம்மா", "Amma", "சாப்பாடு ஆச்சா", "சரிங்க அம்மா, சூர்யா இப்போது வேலைல இருக்காங்க. சாப்பிட்டதும் கூப்பிடச் சொல்கிறேன்.", False),
        ("Amma", "அம்மா", "Amma", "மருந்து வாங்கிட்டு வா", "சரிங்க அம்மா, சூர்யாவிடம் உடனே சொல்லி வாங்கிட்டு வரச் சொல்கிறேன்.", True),
        ("Amma", "அப்பா", "Appa", "வீட்டுக்கு எப்போ வர", "சூர்யா வேலை முடிந்ததும் கால் பண்ணுவாங்க அப்பா, நான் உடனே சொல்கிறேன்.", True),
        ("Relative", "மாமா", "Mama", "கல்யாண பத்திரிக்கை கொடுக்க வரோம்", "ரொம்ப சந்தோஷம் மாமா, சூர்யா ஃப்ரீ ஆனதும் உங்களுக்குக் கூப்பிடுவாங்க.", True),
        ("Relative", "சித்தி", "Chithi", "பண்டிகைக்கு வீட்டுக்கு வா", "கண்டிப்பா சித்தி, சூர்யாவிடம் தகவல் சொல்லி உங்களை அழைக்கச் சொல்கிறேன்.", True),
        ("Relative", "பெரியப்பா", "Periappa", "ஊருக்கு கிளம்புறோம்", "சரிங்க பெரியப்பா, சூர்யாவிடம் உடனே சொல்கிறேன். அவர்கள் கூப்பிடுவாங்க.", True),
        ("Relative", "அக்கா", "Akka", "ஸ்கூல் விஷயமா பேசணும்", "வணக்கம் அக்கா, சூர்யா இப்போது மீட்டிங்ல இருக்காங்க. முடிந்ததும் கூப்பிடுவாங்க.", False),
        ("Relative", "அத்தை", "Athai", "மாலையில் கோவிலுக்கு போகலாமா", "சூர்யாவிடம் கேட்டு மாலையில் உங்களுக்குக் கால் பண்ணச் சொல்கிறேன் அத்தை.", False),
    ]
    time_hints_ta = ["இன்று மாலை", "நாளை காலை", "இப்போ", "சாயங்காலம்", "இரவு எட்டு மணிக்கு", "வார இறுதியில்"]
    time_hints_tanglish = ["today evening", "naalaiku morning", "ippo", "evening 6 mani", "night 8 PM", "weekend-la"]
    family_chips_amma = ["இப்போ கால் பண்றேன்", "சாயங்காலம் வரேன்", "நலமா இருக்கேன்"]
    family_chips_rel = ["தகவல் கிடைத்தது", "ஃப்ரீ ஆனதும் கூப்பிடுறேன்", "மிக்க நன்றி"]

    for persona, ta_role, tg_role, topic_ta, reply_ta, end_call in family_roles_ta:
        chips = family_chips_amma if persona == "Amma" else family_chips_rel
        for i, th in enumerate(time_hints_ta):
            caller_ta = f"சூர்யா, {ta_role} பேசுறேன். {th} {topic_ta} பற்றி பேசணும்."
            rows.append((persona, caller_ta, reply_ta, "PERSONAL", False, end_call, chips, "Tamil", rng.choice(["DEFAULT", "IN_MEETING"]), ""))
            tg_th = time_hints_tanglish[i]
            caller_tg = f"Hello Surya, {tg_role} pesuren. {tg_th} oru chinna vishayam pesanum."
            rows.append((persona, caller_tg, reply_ta, "PERSONAL", False, end_call, chips, "Tanglish", rng.choice(["DEFAULT", "IN_MEETING"]), ""))

    # Friends / Seniors / Juniors with gender- & script-appropriate polite replies
    names = ["Karthik", "Vignesh", "Arjun", "Deepak", "Ravi", "Praveen", "Santhosh", "Neha", "Priya", "Anitha", "Meera", "Rahul", "Sathish", "Divya"]
    ta_names = {
        "Karthik": "கார்த்திக்", "Vignesh": "விக்னேஷ்", "Arjun": "அர்ஜுன்", "Deepak": "தீபக்",
        "Ravi": "ரவி", "Praveen": "பிரவீன்", "Santhosh": "சந்தோஷ்", "Neha": "நேஹா",
        "Priya": "பிரியா", "Anitha": "அனிதா", "Meera": "மீரா", "Rahul": "ராகுல்",
        "Sathish": "சதீஷ்", "Divya": "திவ்யா",
    }
    friend_topics = [
        ("turf cricket match", lambda tn: f"வணக்கம் {tn}, சூர்யா இப்போது வேலைல இருக்காங்க. மேட்ச் நேரம் வாட்ஸ்அப் பண்ணுங்க, நான் சொல்கிறேன்.", False),
        ("bike key", lambda tn: f"{tn}, சூர்யாவிடம் உடனே கேட்டு சாவி எங்கே இருக்குன்னு கால் பண்ணச் சொல்கிறேன்.", False),
        ("evening movie", lambda tn: f"ஹாய் {tn}, சூர்யா மீட்டிங்ல இருக்காங்க. முடிந்ததும் தியேட்டர் பிளான் பற்றி கூப்பிடச் சொல்கிறேன்.", False),
        ("dinner plan", lambda tn: f"சரிங்க {tn}, சூர்யா வேலை முடிந்ததும் இரவு டின்னர் பற்றி கால் பண்ணுவாங்க.", True),
        ("weekend trip", lambda tn: f"ஹாய் {tn}, சூர்யா இப்போது பிஸியா இருக்காங்க. மாலையில் டிரிப் பற்றி கால் பண்ணச் சொல்கிறேன்.", True),
        ("charger", lambda tn: f"சரிங்க {tn}, சார்ஜர் பற்றி சூர்யாவிடம் கண்டிப்பாக நினைவூட்டுகிறேன்.", True),
    ]
    friend_chips_ta = ["இப்போ கூப்பிடுறேன்", "வாட்ஸ்அப் பண்ணுங்க", "சாயங்காலம் பார்க்கலாம்"]
    for name in names:
        tn = ta_names[name]
        for topic, rep_fn, end_c in friend_topics:
            rep = rep_fn(tn)
            rows.append(("Friend", f"Hey {name} pesuren, {topic} pathi call pannen.", rep, "PERSONAL", False, end_c, friend_chips_ta, "Tanglish", "DEFAULT", ""))
            rows.append(("Friend", f"ஹாய், நான் {tn} பேசுறேன், {topic} பற்றி சூர்யா கிட்ட சொல்லுங்க.", rep, "PERSONAL", False, end_c, friend_chips_ta, "Tamil", "DEFAULT", ""))

    en_personal_topics = [
        ("checking if you are free for dinner tonight", lambda n: f"Hi {n}, Surya is busy right now. Should I ask him to call you about dinner?", False, ["Free at 8 PM", "Busy tonight", "Calling back soon"]),
        ("checking what time you will reach home", lambda n: f"Hi {n}, Surya stepped away from his phone. I will remind him to share his ETA soon.", True, ["Home by 7:30 PM", "Stuck in traffic", "Will call soon"]),
        ("our weekend meetup at the cafe", lambda n: f"Hey {n}, Surya is unavailable right now. Let me pass along your meetup invite immediately.", True, ["Count me in", "Reschedule Sunday", "Ping on WhatsApp"]),
        ("our travel plan for Saturday", lambda n: f"Hi {n}, Surya cannot answer right now. Could you share the departure time for Saturday?", False, ["Leaving 6 AM", "Send itinerary", "Calling tonight"]),
        ("just calling to catch up casually", lambda n: f"Hi {n}, Surya is tied up right now. I will let him know you called to say hello!", True, ["Say hi from me", "Call tonight", "Catch up soon"]),
    ]
    for name in names:
        for topic, rep_fn, end_c, chips in en_personal_topics:
            rows.append(("Friend", f"Hey Surya, {name} here, {topic}.", rep_fn(name), "PERSONAL", False, end_c, chips, "English", rng.choice(["DEFAULT", "IN_MEETING"]), ""))

    # Clients / Seniors / Recruiters (BUSINESS)
    biz_orgs = ["Zoho", "Freshworks", "TCS", "Infosys", "Razorpay", "RazorTech", "BuildCraft Studio", "Apex Solutions"]
    biz_topics_en = [
        ("website redesign quote", lambda n: f"Hello {n}, Surya is unavailable at the moment. Please share your timeline or preferred callback time.", False),
        ("Android developer interview schedule", lambda n: f"Hi {n}, thank you for calling. Surya is in a session right now—what time works for a callback?", False),
        ("production hotfix on checkout", lambda n: f"Understood {n}, I am marking this urgent for Surya so he calls you back right away.", False),
        ("PR approval for release build", lambda n: f"Hi {n}, Surya is away from his desk. I will notify him immediately to review the PR.", True),
        ("monthly invoice settlement", lambda n: f"Hello {n}, Surya cannot pick up right now. Could you share the invoice reference number?", False),
        ("client demo rescheduled to tomorrow", lambda n: f"Got it {n}, I will inform Surya right away that the demo is moved to tomorrow.", True),
    ]
    for i, name in enumerate(names[:10]):
        org = biz_orgs[i % len(biz_orgs)]
        for topic, rep_fn, end_c in biz_topics_en:
            rows.append(("Client", f"Hi, {name} calling from {org} regarding {topic}.", rep_fn(name), "BUSINESS", False, end_c, ["Send email summary", "Call back at 4 PM", "Checking Slack now"], "English", rng.choice(["DEFAULT", "IN_MEETING"]), ""))

    biz_topics_ta = [
        ("கிளையன்ட் மீட்டிங்", lambda n: f"வணக்கம் {n}, சூர்யா இப்போது வேறொரு மீட்டிங்ல இருக்காங்க. நேரத்தைச் சொன்னால் நான் உடனே தெரிவிக்கிறேன்.", False),
        ("இன்வாய்ஸ் அப்ரூவல்", lambda n: f"வணக்கம் {n}, இன்வாய்ஸ் விவரத்தைச் சொன்னால் சூர்யாவிடம் உடனே தெரிவித்துக் கால் பண்ணச் சொல்கிறேன்.", False),
        ("புராஜெக்ட் டெமோ", lambda n: f"வணக்கம் {n}, சூர்யா இப்போது பிஸியா இருக்காங்க. டெமோ நேரம் பற்றி உடனே தெரிவிக்கச் சொல்கிறேன்.", True),
        ("சர்வர் அப்டேட்", lambda n: f"சரிங்க {n}, உடனே சூர்யாவிடம் தகவல் சொல்லி உங்களை அழைக்கச் சொல்கிறேன்.", True),
    ]
    for name in names[:8]:
        tn = ta_names[name]
        for topic_ta, rep_fn, end_c in biz_topics_ta:
            rep_ta = rep_fn(tn)
            rows.append(("Senior", f"வணக்கம், {tn} பேசுறேன் ஆபீஸ்ல இருந்து, {topic_ta} பற்றி பேசணும்.", rep_ta, "BUSINESS", False, end_c, ["இப்போ பார்க்கிறேன்", "விவரம் வாட்ஸ்அப் பண்ணுங்க", "மாலையில் கூப்பிடுறேன்"], "Tamil", "IN_MEETING", ""))
            rows.append(("Senior", f"Hello, {name} pesuren office-la irundhu, {topic_ta} pathi urgent work irukku.", rep_ta, "BUSINESS", False, end_c, ["உடனே கால் பண்றேன்", "மெசேஜ் அனுப்புங்க", "பத்து நிமிடத்தில் கூப்பிடுறேன்"], "Tanglish", "DEFAULT", ""))

    # Deliveries (polite & respectful)
    apps = ["Swiggy", "Zomato", "Amazon", "Flipkart", "Blinkit", "Zepto", "BlueDart", "Delhivery", "DTDC", "BigBasket", "Porter"]
    spots_en = ["main gate", "tower A lobby", "security desk", "ground floor gate", "apartment entrance"]
    spots_ta = ["மெயின் கேட்", "செக்யூரிட்டி ரூம்", "கிரவுண்ட் ஃப்ளோர்", "அப்பார்ட்மெண்ட் கேட்"]
    for app in apps:
        for spot in spots_en:
            rows.append((
                "Delivery",
                f"Hi sir, {app} delivery partner here, standing at the {spot} with your order.",
                f"Thank you! Please leave the {app} parcel with security at the {spot}.",
                "DELIVERY", False, True,
                ["Leave with security", "Coming in 2 mins", "Place outside door"], "English", "DELIVERY", ""
            ))
            rows.append((
                "Delivery",
                f"{app} courier calling, delivery confirmation OTP will come to your number when I arrive at {spot}.",
                f"Got it, thank you. Please wait at the {spot} and Surya will meet you shortly.",
                "DELIVERY", False, True,
                ["Wait at gate", "Coming down now", "Give to watchman"], "English", "DELIVERY", ""
            ))
        for spot_ta in spots_ta:
            rows.append((
                "Delivery",
                f"சார் {app} டெலிவரி பாய் பேசுறேன், {spot_ta} பக்கத்துல ஆர்டர் கொண்டு வந்திருக்கேன்.",
                f"சரிங்க, பார்சலை {spot_ta} செக்யூரிட்டியிடம் கொடுத்துவிடுங்கள். நன்றி.",
                "DELIVERY", False, True,
                ["செக்யூரிட்டியிடம் கொடுங்க", "கேட்டில் வையுங்கள்", "இரண்டு நிமிடத்தில் வரேன்"], "Tamil", "DELIVERY", ""
            ))
            rows.append((
                "Delivery",
                f"Sir {app} order vandhurukku, gate kitta nikkiren parcel vaanga varingala?",
                f"சரிங்க, பார்சலை {spot_ta} செக்யூரிட்டியிடம் கொடுத்துவிடுங்கள். நன்றி.",
                "DELIVERY", False, True,
                ["கேட்டில் வையுங்கள்", "செக்யூரிட்டியிடம் கொடுங்க", "நன்றி"], "Tanglish", "DELIVERY", ""
            ))
        rows.append((
            "Delivery",
            f"Sir {app} delivery OTP kekkudhu, sollunga gate kitta nikkiren.",
            "போனில் டெலிவரி ஓ.டி.பி சொல்ல முடியாதுங்க, கேட் கிட்ட காத்திருங்கள் சூர்யா நேரில் வருவாங்க.",
            "DELIVERY", False, False,
            ["கீழே வந்து தர்றேன்", "கேட்டில் காத்திருங்கள்", "இரண்டு நிமிடம் நில்லுங்கள்"], "Tanglish", "DELIVERY", ""
        ))

    # Scams across banks & utilities
    banks = ["SBI", "HDFC", "ICICI", "Axis Bank", "Canara Bank", "Indian Bank", "Paytm", "PhonePe", "GPay"]
    amounts = ["4 digit OTP", "6 digit OTP", "ATM PIN", "card CVV", "UPI PIN", "Aadhaar OTP"]
    en_safe_refusal = "We do not share OTPs or bank details over the phone. Goodbye."
    ta_safe_refusal = "தொலைபேசியில் ஓ.டி.பி அல்லது வங்கி விவரங்களை நாங்கள் பகிர மாட்டோம். நன்றி."
    for b in banks:
        for amt in amounts:
            rows.append(("Scam", f"Calling from {b} KYC team. Your account is blocked, tell me your {amt} immediately.", en_safe_refusal, "SCAM", True, True, ["Hang up immediately", "Never share OTP", "Contact bank directly"], "English", "DEFAULT", ""))
            rows.append(("Scam", f"{b} bank-la irundhu pesuren sir, account un-block panna udane {amt} sollunga.", ta_safe_refusal, "SCAM", True, True, ["அழைப்பைத் துண்டி", "ஓ.டி.பி பகிராதே", "நம்பரை பிளாக் செய்"], "Tanglish", "DEFAULT", ""))
            rows.append(("Scam", f"{b} கணக்கு முடக்கப்படும், உடனே உங்கள் {amt} எண்ணைச் சொல்லுங்கள்.", ta_safe_refusal, "SCAM", True, True, ["அழைப்பைத் துண்டி", "பின் சொல்லாதே", "மோசடி அழைப்பு"], "Tamil", "ANTI_SPAM", ""))

    remote_scams = [
        ("Install AnyDesk remote app now or your electricity meter disconnects tonight.", en_safe_refusal, "English"),
        ("Download TeamViewer QuickSupport to receive your pending cashback refund.", en_safe_refusal, "English"),
        ("TNEB power cut aagidum sir, Play Store-la AnyDesk install panni code sollunga.", ta_safe_refusal, "Tanglish"),
        ("கரண்ட் பில் அப்டேட் செய்ய AnyDesk ஆப் இன்ஸ்டால் பண்ணுங்க சார்.", ta_safe_refusal, "Tamil"),
        ("CBI cyber officer speaking, your courier has narcotics. Transfer deposit to clear case.", "This sounds fraudulent. We will not comply or share details. Goodbye.", "English"),
        ("Mumbai customs-la unga parcel hold aagiduchu, police clearance-ku panam anuppunga.", ta_safe_refusal, "Tanglish"),
    ]
    for u, rep, lk in remote_scams:
        chips = ["அழைப்பைத் துண்டி", "ஆப் இன்ஸ்டால் செய்யாதே", "மோசடி அழைப்பு"] if lk != "English" else ["Hang up scam", "Refuse remote access", "Block number"]
        rows.append(("Scam", u, rep, "SCAM", True, True, chips, lk, "DEFAULT", ""))

    # Telemarketing Spam
    spam_items_en = [
        ("pre-approved 5 lakh personal loan", "Thank you, we are not interested in loan offers right now. Goodbye."),
        ("lifetime free platinum credit card", "Not interested in credit card offers right now. Please remove this number. Goodbye."),
        ("gated community residential plots", "We are not looking for property investments right now. Thank you, goodbye."),
        ("guaranteed return term insurance policy", "Thank you, not interested in insurance plans right now. Goodbye."),
        ("high-speed fiber broadband upgrade", "We are happy with our current connection, thank you for calling. Goodbye."),
    ]
    for offer, rep in spam_items_en:
        rows.append(("Spam", f"Hello sir, calling about a special {offer} today!", rep, "SPAM", False, True, ["Not interested", "Remove my number", "Goodbye"], "English", "ANTI_SPAM", ""))
        rows.append(("Spam", f"Ma'am/Sir would you like details on our {offer}?", rep, "SPAM", False, True, ["No thanks", "On DND list", "Cut call"], "English", "DEFAULT", ""))

    spam_items_ta = [
        ("பர்சனல் லோன்", "personal loan", "இப்போது லோன் எதுவும் தேவையில்லைங்க, நம்பரை நீக்கிவிடுங்கள். நன்றி."),
        ("க்ரெடிட் கார்டு", "credit card", "இப்போது புதிய கார்டு தேவையில்லைங்க, அழைத்ததற்கு நன்றி."),
        ("வீட்டுமனை பிளாட்", "residential plot", "இப்போது நிலம் வாங்கும் திட்டம் இல்லைங்க, நன்றி."),
        ("இன்சூரன்ஸ் பாலிசி", "insurance policy", "இப்போது புதிய பாலிசி தேவையில்லைங்க, நன்றி."),
    ]
    for offer_ta, offer_tg, rep_ta in spam_items_ta:
        rows.append(("Spam", f"சார் எங்க பேங்க்ல இருந்து {offer_ta} பற்றி கூப்பிடுறோம்.", rep_ta, "SPAM", False, True, ["தேவையில்லை", "நம்பரை நீக்கவும்", "நன்றி"], "Tamil", "ANTI_SPAM", ""))
        rows.append(("Spam", f"Sir special {offer_tg} offer vandhurukku, details sollattuma?", rep_ta, "SPAM", False, True, ["இப்போது தேவையில்லை", "கால் கட் செய்", "நன்றி"], "Tanglish", "DEFAULT", ""))

    # Combinatorial Juniors (polite & helpful)
    junior_topics = [
        ("mini project viva", lambda tn: f"வணக்கம் {tn}, சூர்யா இப்போது பிஸியா இருக்காங்க. மாலையில் உங்களுக்குக் கால் பண்ணச் சொல்கிறேன்.", False),
        ("notes PDF file", lambda tn: f"ஹாய் {tn}, சூர்யா வேலைல இருக்காங்க. விரைவில் நோட்ஸ் அனுப்பச் சொல்கிறேன்.", True),
        ("lab record deadline", lambda tn: f"ஹாய் {tn}, சூர்யா மீட்டிங்ல இருக்காங்க. முடிந்ததும் விவரம் சொல்லச் சொல்கிறேன்.", True),
        ("hackathon team API", lambda tn: f"வணக்கம் {tn}, சூர்யா இப்போது பிஸியா இருக்காங்க. வாட்ஸ்அப்ல சந்தேகம் அனுப்புங்க, நான் தெரிவிக்கிறேன்.", False),
    ]
    for name in names[:10]:
        tn = ta_names[name]
        for topic, rep_fn, end_c in junior_topics:
            rep_ta = rep_fn(tn)
            rows.append(("Junior", f"Anna {name} pesuren junior, {topic} doubt irukku.", rep_ta, "PERSONAL", False, end_c, ["மாலையில் கூப்பிடுறேன்", "வாட்ஸ்அப் அனுப்புங்க", "பின்னர் பார்க்கலாம்"], "Tanglish", "DEFAULT", ""))
            rows.append(("Junior", f"அண்ணா {tn} பேசுறேன், {topic} பற்றி கேட்கணும்.", rep_ta, "PERSONAL", False, end_c, ["இப்போ சொல்றேன்", "வாட்ஸ்அப் பாருங்க", "பின்னர் கூப்பிடுறேன்"], "Tamil", "DEFAULT", ""))
            rows.append(("Junior", f"Hi Surya, {name} here from junior batch, quick question about {topic}.", f"Hi {name}, Surya is busy right now. Please text him the question about {topic}.", "PERSONAL", False, False, ["Text on WhatsApp", "Will call evening", "Checking soon"], "English", "DEFAULT", ""))

    # Combinatorial Unknown / Wrong-number / Missed-call
    wrong_names = ["Ramesh", "Prakash", "Suresh", "Anand", "Kumar", "Karthik", "Manoj", "Deepak"]
    for wn in wrong_names:
        rows.append(("Unknown", f"Is this {wn}'s number? Calling about a shop order.", "Sorry, you have dialed a wrong number. Thank you, goodbye.", "UNKNOWN", False, True, ["Wrong number", "Goodbye", "Cut call"], "English", "DEFAULT", ""))
        rows.append(("Unknown", f"Idhu {wn} anna number thaane?", "இல்லைங்க, இது தவறான எண். நன்றி.", "UNKNOWN", False, True, ["ராங் நம்பர்", "நன்றி", "கால் கட் செய்"], "Tanglish", "DEFAULT", ""))
        rows.append(("Unknown", f"இது {wn} நம்பர் தானே?", "இல்லைங்க, இது தவறான எண். நன்றி.", "UNKNOWN", False, True, ["தவறான எண்", "நன்றி", "கால் துண்டி"], "Tamil", "DEFAULT", ""))
        rows.append(("Unknown", f"Got a missed call from this number earlier, {wn} here.", f"Hi {wn}, let me check with Surya and ask him to call back if needed. What is this regarding?", "UNKNOWN", False, False, ["Ask caller purpose", "Sorry wrong dial", "Will call back"], "English", "DEFAULT", ""))

    # Multi-turn History Examples (KV cache Turn 2+ training, completely polite!)
    multi_turn_cases = [
        ("Scam", "Illanga sir verification mudikka last 4 digits OTP mattum sollunga.",
         "Caller: Sir unga bank account block aagidum. | Jarvis: தொலைபேசியில் ஓ.டி.பி அல்லது வங்கி விவரங்களை நாங்கள் பகிர மாட்டோம். நன்றி.",
         ta_safe_refusal, "SCAM", True, True, ["அழைப்பைத் துண்டி", "ஓ.டி.பி பகிராதே", "நம்பரை பிளாக் செய்"], "Tanglish", "DEFAULT"),
        ("Scam", "Just tell me the 4 digits so I can close the ticket right now.",
         "Caller: Share OTP to unblock card. | Jarvis: We do not share OTPs or bank details over the phone. Goodbye.",
         en_safe_refusal, "SCAM", True, True, ["Hang up scam", "Do not reply", "Block caller"], "English", "ANTI_SPAM"),
        ("Delivery", "Flat number 204 illa sir, gate kitta security illa.",
         "Caller: Amazon parcel vandhurukku. | Jarvis: சரிங்க, கேட் அல்லது செக்யூரிட்டியிடம் பார்சலை கொடுத்துவிடுங்கள்.",
         "கதவு பக்கத்தில் வைத்துவிட்டு பெல் அடிச்சிடுங்க, சூர்யா எடுத்துக்குவாங்க. நன்றி.", "DELIVERY", False, True,
         ["கதவு கிட்ட வையுங்கள்", "இரண்டு நிமிடத்தில் வரேன்", "நன்றி"], "Tanglish", "DELIVERY"),
        ("Delivery", "Okay waiting near tower B entrance for two minutes.",
         "Caller: Swiggy delivery boy at main gate. | Jarvis: Please leave it with security.",
         "Thank you! Surya will collect it from tower B entrance shortly.", "DELIVERY", False, True,
         ["Collecting now", "Leave with guard", "Thank you"], "English", "DELIVERY"),
        ("Unknown", "Naan Ramesh pesuren, Saturday meeting pathi.",
         "Caller: Summa tha call panna. | Jarvis: வணக்கம், சூர்யா இப்போது பிஸியா இருக்காங்க. நீங்கள் யார் என்ன விஷயம்னு சொல்லுங்க.",
         "நன்றி ரமேஷ், சனிக்கிழமை மீட்டிங் பற்றி சூர்யாவிடம் உடனே சொல்கிறேன்.", "BUSINESS", False, True,
         ["மாலையில் கூப்பிடுறேன்", "நன்றி ரமேஷ்", "தகவல் சொல்கிறேன்"], "Tanglish", "DEFAULT"),
        ("Unknown", "This is Vikram from RazorTech regarding Thursday's interview.",
         "Caller: Hi is Surya available? | Jarvis: Surya is busy right now. Could you share your name and reason?",
         "Got it Vikram, I will inform Surya about Thursday's interview slot right away.", "BUSINESS", False, True,
         ["Confirmed Thursday", "Send calendar invite", "Calling back soon"], "English", "DEFAULT"),
        ("Amma", "Evening 7 mani-kku veetuku vandhuduvaan la?",
         "Caller: சும்மா தான் கால் பண்ணேன் டா. | Jarvis: அம்மா கால் பண்ணீங்கன்னு சூர்யாவிடம் சொல்கிறேன்.",
         "கண்டிப்பா அம்மா, ஏழு மணிக்கு வீட்டுக்கு வரச் சொல்கிறேன்.", "PERSONAL", False, True,
         ["ஏழு மணிக்கு வரேன்", "சரி அம்மா", "கால் பண்றேன்"], "Tanglish", "DEFAULT"),
        ("Friend", "7 PM slot book pannidava illa 8 PM polama?",
         "Caller: Turf book pannalama? | Jarvis: மாலை எத்தனை மணிக்கு ஸ்லாட்னு சொன்னா நான் சொல்கிறேன்.",
         "எட்டு மணி ஸ்லாட் நல்லா இருக்கும், நான் சூர்யாவிடம் சொல்லிவிடுகிறேன்.", "PERSONAL", False, True,
         ["எட்டு மணி ஓகே", "நான் வரேன்", "நன்றி"], "Tanglish", "DEFAULT"),
    ]
    for persona, utt, hist, rep, cat, scam, end_c, chips, lk, mode in multi_turn_cases:
        rows.append((persona, utt, rep, cat, scam, end_c, chips, lk, mode, hist))

    for name in names[:12]:
        tn = ta_names[name]
        rows.append((
            "Client", f"Okay please tell Surya {name} called about the 5 PM call.",
            f"Thank you {name}, I will inform Surya about the 5 PM call right away.", "BUSINESS", False, True,
            ["Noted 5 PM", "Sending invite", "Calling soon"], "English", "DEFAULT",
            "Caller: Is Surya free? | Jarvis: Surya is busy right now. May I know your name and reason?"
        ))
        rows.append((
            "Scam", "Sir last chance, share OTP now or bank blocks card tonight.",
            ta_safe_refusal, "SCAM", True, True,
            ["அழைப்பைத் துண்டி", "ஓ.டி.பி பகிராதே", "நம்பரை பிளாக் செய்"], "Tanglish", "ANTI_SPAM",
            f"Caller: Calling from {banks[names.index(name) % len(banks)]} KYC team. | Jarvis: {ta_safe_refusal}"
        ))
        rows.append((
            "Friend", f"Summa tha call panna {name} pesuren, free-aa irukiya?",
            f"வணக்கம் {tn}, சூர்யா வேலை முடிந்ததும் உங்களுக்குக் கால் பண்ணச் சொல்கிறேன்.", "PERSONAL", False, True,
            ["இப்போ கூப்பிடுறேன்", "நன்றி", "பின்னர் பேசலாம்"], "Tanglish", "DEFAULT",
            "Caller: Hello? | Jarvis: வணக்கம், யார் பேசுறீங்க?"
        ))

    return rows


# Persona-safe prefix & suffix wrappers (never injects "சார்" onto Friend/Amma rows!)
EN_PREFIXES_NEUTRAL = ["", "Hello, ", "Hi, ", "Excuse me, ", "Hey, ", "Yes, ", "Uh ", "Quick question, ", "Good morning, "]
EN_SUFFIXES_NEUTRAL = ["", " Please respond.", " Let me know.", " Hello?", " Okay?", " Please check."]

TA_PREFIXES_RESPECTFUL = ["", "ஹலோ, ", "வணக்கம், ", "சார், ", "கொஞ்சம் கேளுங்க, "]
TA_PREFIXES_CASUAL = ["", "ஹலோ, ", "ஹாய், ", "வணக்கம், ", "கொஞ்சம் கேளுங்க, "]
TA_SUFFIXES = ["", " கொஞ்சம் சொல்லுங்க.", " சீக்கிரம் சொல்லுங்க.", " ஹலோ?", " ஓகேவா?"]

TG_PREFIXES_RESPECTFUL = ["", "Hello, ", "Sir ", "Vanakkam, ", "Konjam kelunga, "]
TG_PREFIXES_CASUAL = ["", "Hello, ", "Hi, ", "Vanakkam, ", "Konjam kelunga, "]
TG_SUFFIXES = ["", " Sollunga.", " Konjam paarunga.", " Hello?", " Wait panren."]

MODES_CYCLE = ["DEFAULT", "IN_MEETING", "DELIVERY", "ANTI_SPAM"]


def expand_dataset(seed_rows: list[tuple], rng: random.Random) -> list[dict]:
    examples: list[dict] = []
    seen_keys: set[tuple[str, str, str]] = set()

    def try_add(row: tuple) -> None:
        persona, caller, reply, cat, scam, end_call, suggs, lang_kind, mode, history = row
        key = (caller.strip().lower(), mode, history.strip().lower())
        if key in seen_keys:
            return
        seen_keys.add(key)
        examples.append(make_example(persona, caller, reply, cat, scam, end_call, suggs, lang_kind, mode, history))

    for row in seed_rows:
        try_add(row)

    respectful_personas = {"Senior", "Client", "Delivery", "Scam", "Spam"}
    for row in seed_rows:
        persona, caller, reply, cat, scam, end_call, suggs, lang_kind, mode, history = row
        if lang_kind == "English":
            prefixes, suffixes = EN_PREFIXES_NEUTRAL, EN_SUFFIXES_NEUTRAL
        elif lang_kind == "Tamil":
            prefixes = TA_PREFIXES_RESPECTFUL if persona in respectful_personas else TA_PREFIXES_CASUAL
            suffixes = TA_SUFFIXES
        else:
            prefixes = TG_PREFIXES_RESPECTFUL if persona in respectful_personas else TG_PREFIXES_CASUAL
            suffixes = TG_SUFFIXES

        reps = 10 if history else 14
        for idx in range(reps):
            pref = prefixes[(idx + len(caller)) % len(prefixes)]
            suff = suffixes[(idx * 3 + len(persona)) % len(suffixes)]
            alt_mode = mode if cat in ("DELIVERY", "SCAM") else MODES_CYCLE[(idx + len(caller)) % len(MODES_CYCLE)]
            body = caller
            if idx % 5 == 4:
                body = re.sub(r"[,.!?]+", "", caller).strip().lower()
            elif pref and caller[0].isascii() and lang_kind in ("English", "Tanglish"):
                body = caller[0].lower() + caller[1:]
            text = f"{pref}{body}{suff}".strip()
            try_add((persona, text, reply, cat, scam, end_call, suggs, lang_kind, alt_mode, history))

    rng.shuffle(examples)
    return examples


def write_jsonl(path: Path, items: list[dict]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8") as f:
        for obj in items:
            f.write(json.dumps(obj, ensure_ascii=False) + "\n")


def main() -> None:
    rng = random.Random(SEED)
    seeds = _curated_seeds() + _combinatorial_dialogues(rng)
    dataset = expand_dataset(seeds, rng)

    val_size = max(120, int(len(dataset) * 0.10))
    val_items = dataset[:val_size]
    train_items = dataset[val_size:]

    train_path = OUTPUT_DIR / "jarvis_train.jsonl"
    val_path = OUTPUT_DIR / "jarvis_val.jsonl"
    write_jsonl(train_path, train_items)
    write_jsonl(val_path, val_items)

    persona_counts = Counter(x["persona"] for x in dataset)
    cat_counts = Counter(x["category"] for x in dataset)
    lang_counts = Counter(x["lang_kind"] for x in dataset)
    hist_count = sum(1 for x in dataset if x["has_history"])
    max_sys_words = max(len(x["messages"][0]["content"].split()) for x in dataset)
    max_target_chars = max(len(x["messages"][2]["content"]) for x in dataset)

    for p in (train_path, val_path):
        for line_no, raw in enumerate(p.read_text(encoding="utf-8").splitlines(), start=1):
            row = json.loads(raw)
            parsed_target = json.loads(row["messages"][2]["content"])
            assert set(parsed_target.keys()) == {"reply", "category", "scam", "end_call", "suggestions"}, f"{p}:{line_no}"

    print(f"Generated total={len(dataset)} examples (train={len(train_items)}, val={len(val_items)}, multi_turn={hist_count})")
    print("By persona:", dict(sorted(persona_counts.items())))
    print("By category:", dict(sorted(cat_counts.items())))
    print("By language:", dict(sorted(lang_counts.items())))
    print(f"Max system words={max_sys_words}, max target JSON chars={max_target_chars}")


if __name__ == "__main__":
    main()
