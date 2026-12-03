package com.surya.jarvis.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.telecom.TelecomManager
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.surya.jarvis.call.ContactInfo
import com.surya.jarvis.call.ContactsLookup
import com.surya.jarvis.call.PermissionAudit
import com.surya.jarvis.databinding.ActivityDialerBinding
import com.surya.jarvis.databinding.ItemContactBinding

class DialerFragment : Fragment() {

    private var _binding: ActivityDialerBinding? = null
    private val binding get() = _binding!!
    private val adapter = ContactsAdapter { contact ->
        binding.etPhoneNumber.setText(contact.number)
        placeCall(contact.number)
    }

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

        arguments?.getString(ARG_PREFILL_NUMBER)?.let { num ->
            if (num.isNotBlank()) binding.etPhoneNumber.setText(num)
        }

        binding.btnPlaceCall.setOnClickListener {
            placeCall(binding.etPhoneNumber.text.toString().trim())
        }

        binding.etContactSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                loadContacts(s?.toString().orEmpty())
            }

            override fun afterTextChanged(s: Editable?) {}
        })

        loadContacts("")
    }

    fun setPrefilledNumber(number: String) {
        if (_binding != null) {
            binding.etPhoneNumber.setText(number)
        }
    }

    private fun loadContacts(query: String) {
        val ctx = context ?: return
        Thread {
            val contacts = ContactsLookup.searchContacts(ctx, query)
            activity?.runOnUiThread {
                if (_binding != null) adapter.submit(contacts)
            }
        }.start()
    }

    private fun placeCall(number: String) {
        if (number.isBlank()) {
            Toast.makeText(requireContext(), "Enter a number", Toast.LENGTH_SHORT).show()
            return
        }
        val ctx = requireContext()
        val hasCallPhone = PermissionAudit.hasPermission(ctx, Manifest.permission.CALL_PHONE)
        val hasCallPriv = PermissionAudit.hasPermission(ctx, "android.permission.CALL_PRIVILEGED")
        if (!hasCallPhone && !hasCallPriv) {
            Toast.makeText(ctx, "CALL_PHONE permission denied (logged)", Toast.LENGTH_LONG).show()
            return
        }

        val uri = Uri.fromParts("tel", number, null)
        try {
            val tm = ctx.getSystemService(TelecomManager::class.java)
            tm?.placeCall(uri, Bundle())
        } catch (e: SecurityException) {
            Log.e(TAG, "TelecomManager.placeCall denied", e)
            startActivity(Intent(Intent.ACTION_CALL, uri))
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private class ContactsAdapter(
        private val onDial: (ContactInfo) -> Unit
    ) : RecyclerView.Adapter<ContactsAdapter.VH>() {

        private val items = ArrayList<ContactInfo>()

        fun submit(list: List<ContactInfo>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        class VH(val b: ItemContactBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemContactBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val c = items[position]
            val starPrefix = if (c.isStarred) "* " else ""
            holder.b.tvContactName.text = "$starPrefix${c.displayName}"
            holder.b.tvContactNumber.text = c.number
            holder.b.btnCallContact.setOnClickListener { onDial(c) }
        }
    }

    companion object {
        private const val TAG = "JarvisDialer"
        private const val ARG_PREFILL_NUMBER = "prefill_number"

        fun newInstance(prefill: String = ""): DialerFragment = DialerFragment().apply {
            arguments = Bundle().apply { putString(ARG_PREFILL_NUMBER, prefill) }
        }
    }
}
