package com.surya.jarvis.ui

import android.content.ClipboardManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import com.surya.jarvis.call.CallActionHelper
import com.surya.jarvis.call.ContactInfo
import com.surya.jarvis.call.ContactsLookup
import com.surya.jarvis.call.DeviceCallLogRepository
import com.surya.jarvis.databinding.ActivityDialerBinding

class DialerFragment : Fragment() {

    private var _binding: ActivityDialerBinding? = null
    private val binding get() = _binding!!

    private var cachedContacts: List<ContactInfo> = emptyList()
    private var recentQuickDial: List<ContactInfo> = emptyList()
    private var toneGenerator: ToneGenerator? = null

    private val adapter = ContactsListAdapter(
        onOpenDetail = { contact ->
            binding.etPhoneNumber.setText(contact.number)
            binding.etPhoneNumber.setSelection(contact.number.length)
            setKeypadExpanded(true)
        },
        onDial = { contact ->
            CallActionHelper.placeCall(requireContext(), contact.number)
        }
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = ActivityDialerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.rvContacts.layoutManager = LinearLayoutManager(requireContext())
        binding.rvContacts.adapter = adapter

        binding.etPhoneNumber.showSoftInputOnFocus = false

        try {
            toneGenerator = ToneGenerator(AudioManager.STREAM_DTMF, 65)
        } catch (_: Throwable) {
            toneGenerator = null
        }

        arguments?.getString(ARG_PREFILL_NUMBER)?.let { num ->
            if (num.isNotBlank()) {
                binding.etPhoneNumber.setText(num)
                binding.etPhoneNumber.setSelection(num.length)
            }
        }

        wireKeypad()

        binding.btnPlaceCall.setOnClickListener {
            val number = binding.etPhoneNumber.text?.toString()?.trim().orEmpty()
            if (number.isBlank()) {
                val last = recentQuickDial.firstOrNull()?.number
                if (!last.isNullOrBlank()) {
                    binding.etPhoneNumber.setText(last)
                    binding.etPhoneNumber.setSelection(last.length)
                } else {
                    Toast.makeText(requireContext(), "Enter a number to call", Toast.LENGTH_SHORT).show()
                }
            } else {
                CallActionHelper.placeCall(requireContext(), number)
            }
        }

        binding.btnDialerAddContact.setOnClickListener {
            CallActionHelper.openAddContact(requireContext(), binding.etPhoneNumber.text?.toString().orEmpty())
        }

        binding.btnDialSms.setOnClickListener {
            val num = binding.etPhoneNumber.text?.toString()?.trim().orEmpty()
            CallActionHelper.openSms(requireContext(), num)
        }

        binding.btnDialPaste.setOnClickListener {
            val num = binding.etPhoneNumber.text?.toString()?.trim().orEmpty()
            if (num.isNotEmpty()) {
                CallActionHelper.copyToClipboard(requireContext(), "Phone number", num)
            } else {
                val cm = requireContext().getSystemService(ClipboardManager::class.java)
                val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(requireContext())?.toString().orEmpty()
                val cleaned = clip.filter { it.isDigit() || it in setOf('+', '*', '#') }
                if (cleaned.isNotEmpty()) {
                    binding.etPhoneNumber.setText(cleaned)
                    binding.etPhoneNumber.setSelection(cleaned.length)
                } else {
                    Toast.makeText(requireContext(), "Clipboard has no phone number", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnHideDialpad.setOnClickListener { setKeypadExpanded(false) }
        binding.fabShowDialpad.setOnClickListener { setKeypadExpanded(true) }

        binding.etPhoneNumber.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refreshMatches(s?.toString().orEmpty())
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })

        loadDirectoryAndRecents()
    }

    override fun onResume() {
        super.onResume()
        loadDirectoryAndRecents()
    }

    fun setPrefilledNumber(number: String) {
        if (_binding != null) {
            binding.etPhoneNumber.setText(number)
            binding.etPhoneNumber.setSelection(number.length)
            setKeypadExpanded(true)
        }
    }

    private fun setKeypadExpanded(expanded: Boolean) {
        if (_binding == null) return
        binding.layoutDialpadContainer.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.fabShowDialpad.visibility = if (expanded) View.GONE else View.VISIBLE
    }

    private fun wireKeypad() {
        val g = binding.dialpadGrid
        val keys = listOf(
            g.key1 to ('1' to ToneGenerator.TONE_DTMF_1),
            g.key2 to ('2' to ToneGenerator.TONE_DTMF_2),
            g.key3 to ('3' to ToneGenerator.TONE_DTMF_3),
            g.key4 to ('4' to ToneGenerator.TONE_DTMF_4),
            g.key5 to ('5' to ToneGenerator.TONE_DTMF_5),
            g.key6 to ('6' to ToneGenerator.TONE_DTMF_6),
            g.key7 to ('7' to ToneGenerator.TONE_DTMF_7),
            g.key8 to ('8' to ToneGenerator.TONE_DTMF_8),
            g.key9 to ('9' to ToneGenerator.TONE_DTMF_9),
            g.keyStar to ('*' to ToneGenerator.TONE_DTMF_S),
            g.key0 to ('0' to ToneGenerator.TONE_DTMF_0),
            g.keyHash to ('#' to ToneGenerator.TONE_DTMF_P)
        )
        for ((view, pair) in keys) {
            val (ch, tone) = pair
            view.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                playShortTone(tone)
                appendDigit(ch)
            }
        }
        g.key0.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            appendDigit('+')
            true
        }
        binding.btnDialBackspace.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            deleteOneChar()
        }
        binding.btnDialBackspace.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            binding.etPhoneNumber.setText("")
            true
        }
    }

    private fun playShortTone(tone: Int) {
        try {
            toneGenerator?.startTone(tone, 80)
        } catch (_: Throwable) {
        }
    }

    private fun appendDigit(ch: Char) {
        val et = binding.etPhoneNumber
        val editable = et.text ?: return
        val start = et.selectionStart.coerceAtLeast(0)
        val end = et.selectionEnd.coerceAtLeast(0)
        val min = minOf(start, end)
        val max = maxOf(start, end)
        editable.replace(min, max, ch.toString())
    }

    private fun deleteOneChar() {
        val et = binding.etPhoneNumber
        val editable = et.text ?: return
        if (editable.isEmpty()) return
        val start = et.selectionStart.coerceAtLeast(0)
        val end = et.selectionEnd.coerceAtLeast(0)
        if (start != end) {
            editable.delete(minOf(start, end), maxOf(start, end))
        } else if (start > 0) {
            editable.delete(start - 1, start)
        } else {
            editable.delete(editable.length - 1, editable.length)
        }
    }

    private fun loadDirectoryAndRecents() {
        val ctx = context ?: return
        Thread {
            val contacts = ContactsLookup.loadAllContacts(ctx)
            val recentCalls = DeviceCallLogRepository.loadRecentCalls(ctx, limit = 25)
            val seen = HashSet<String>()
            val recentsAsContacts = ArrayList<ContactInfo>()
            for (dc in recentCalls) {
                if (!CallActionHelper.isCallableNumber(dc.number)) continue
                val key = dc.number.filter(Char::isDigit).takeLast(10).ifBlank { dc.number }
                if (seen.add(key)) {
                    val matched = contacts.firstOrNull { c ->
                        c.numbers.any { it.number.filter(Char::isDigit).takeLast(10) == key }
                    }
                    recentsAsContacts.add(
                        matched ?: ContactInfo(
                            displayName = dc.cachedName.ifBlank { dc.number },
                            number = dc.number,
                            isInContacts = dc.cachedName.isNotBlank(),
                            isStarred = false
                        )
                    )
                }
            }
            val favorites = contacts.filter { it.isStarred }
            val mergedQuick = (favorites + recentsAsContacts).distinctBy {
                it.number.filter(Char::isDigit).takeLast(10).ifBlank { it.number }
            }

            activity?.runOnUiThread {
                if (_binding != null) {
                    cachedContacts = contacts
                    recentQuickDial = mergedQuick
                    refreshMatches(binding.etPhoneNumber.text?.toString().orEmpty())
                }
            }
        }.start()
    }

    private fun refreshMatches(query: String) {
        if (_binding == null) return
        val q = query.trim()
        if (q.isEmpty()) {
            binding.tvDialerHeader.text = if (recentQuickDial.isNotEmpty()) {
                "FAVORITES & RECENTLY CALLED"
            } else {
                "CONTACTS"
            }
            binding.btnDialerAddContact.visibility = View.GONE
            binding.tvDialMatchedContact.visibility = View.GONE
            val list = if (recentQuickDial.isNotEmpty()) recentQuickDial else cachedContacts.take(25)
            adapter.submit(list)
            binding.tvDialMatchesEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            return
        }

        val matches = ContactsLookup.filterContacts(cachedContacts, q, limit = 80)
        adapter.submit(matches)
        binding.tvDialerHeader.text = "T9 & NUMBER MATCHES (${matches.size})"

        val queryDigits = q.filter(Char::isDigit)
        val exactMatch = matches.firstOrNull { c ->
            c.numbers.any { n ->
                val d = n.number.filter(Char::isDigit)
                queryDigits.length >= 6 && (d == queryDigits || d.endsWith(queryDigits) || queryDigits.endsWith(d))
            }
        }
        if (exactMatch != null) {
            binding.tvDialMatchedContact.visibility = View.VISIBLE
            binding.tvDialMatchedContact.text = exactMatch.displayName
            binding.btnDialerAddContact.visibility = View.GONE
        } else {
            binding.tvDialMatchedContact.visibility = View.GONE
            binding.btnDialerAddContact.visibility =
                if (queryDigits.length >= 3) View.VISIBLE else View.GONE
        }

        binding.tvDialMatchesEmpty.visibility = if (matches.isEmpty()) View.VISIBLE else View.GONE
        if (matches.isEmpty()) {
            binding.tvDialMatchesEmpty.text = "No matching contact for \"$q\" — tap Call or + Save Contact"
        }
    }

    override fun onDestroyView() {
        try {
            toneGenerator?.release()
        } catch (_: Throwable) {
        }
        toneGenerator = null
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val ARG_PREFILL_NUMBER = "prefill_number"

        fun newInstance(prefill: String = ""): DialerFragment = DialerFragment().apply {
            arguments = Bundle().apply { putString(ARG_PREFILL_NUMBER, prefill) }
        }
    }
}
