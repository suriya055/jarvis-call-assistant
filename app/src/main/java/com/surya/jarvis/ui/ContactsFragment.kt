package com.surya.jarvis.ui

import android.Manifest
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.surya.jarvis.R
import com.surya.jarvis.call.CallActionHelper
import com.surya.jarvis.call.ContactInfo
import com.surya.jarvis.call.ContactsLookup
import com.surya.jarvis.call.PermissionAudit
import com.surya.jarvis.databinding.DialogContactDetailBinding
import com.surya.jarvis.databinding.FragmentContactsBinding
import com.surya.jarvis.databinding.ItemContactBinding
import com.surya.jarvis.databinding.ItemContactDetailNumberBinding
import com.surya.jarvis.databinding.ItemFavoriteChipBinding

class ContactsFragment : Fragment() {

    private var _binding: FragmentContactsBinding? = null
    private val binding get() = _binding!!

    private var allContacts: List<ContactInfo> = emptyList()
    private val contactsAdapter = ContactsListAdapter(
        onOpenDetail = ::showContactDetailDialog,
        onDial = { contact -> CallActionHelper.placeCall(requireContext(), contact.number) }
    )
    private val favoritesAdapter = FavoritesAdapter(
        onOpenDetail = ::showContactDetailDialog
    )

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        loadContacts()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentContactsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.rvFavorites.layoutManager =
            LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        binding.rvFavorites.adapter = favoritesAdapter

        binding.rvContactsList.layoutManager = LinearLayoutManager(requireContext())
        binding.rvContactsList.adapter = contactsAdapter

        val openAddContact: (View) -> Unit = {
            CallActionHelper.openAddContact(requireContext())
        }
        binding.btnNewContactTop.setOnClickListener(openAddContact)
        binding.fabAddContact.setOnClickListener(openAddContact)

        binding.btnGrantContactsPerm.setOnClickListener {
            permLauncher.launch(
                arrayOf(Manifest.permission.READ_CONTACTS)
            )
        }

        binding.btnClearContactsSearch.setOnClickListener {
            binding.etContactsSearch.setText("")
        }

        binding.etContactsSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString().orEmpty()
                binding.btnClearContactsSearch.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                applyFilter(q)
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    override fun onResume() {
        super.onResume()
        loadContacts()
    }

    private fun loadContacts() {
        val ctx = context ?: return
        val hasRead = PermissionAudit.hasPermission(ctx, Manifest.permission.READ_CONTACTS)
        binding.cardContactsPermPrompt.visibility = if (hasRead) View.GONE else View.VISIBLE
        if (!hasRead) {
            binding.tvContactsCount.text = "Contacts permission needed"
            binding.layoutFavoritesSection.visibility = View.GONE
            binding.tvContactsEmpty.visibility = View.GONE
            contactsAdapter.submit(emptyList())
            return
        }

        Thread {
            val loaded = ContactsLookup.loadAllContacts(ctx)
            activity?.runOnUiThread {
                if (_binding == null) return@runOnUiThread
                allContacts = loaded
                applyFilter(binding.etContactsSearch.text?.toString().orEmpty())
            }
        }.start()
    }

    private fun applyFilter(query: String) {
        if (_binding == null) return
        val filtered = ContactsLookup.filterContacts(allContacts, query, limit = 2000)
        val starred = if (query.isBlank()) allContacts.filter { it.isStarred } else emptyList()

        favoritesAdapter.submit(starred)
        binding.layoutFavoritesSection.visibility = if (starred.isNotEmpty()) View.VISIBLE else View.GONE

        contactsAdapter.submit(filtered)
        binding.tvContactsCount.text = if (query.isBlank()) {
            "${allContacts.size} contacts"
        } else {
            "${filtered.size} of ${allContacts.size} matching"
        }
        val showEmpty = PermissionAudit.hasPermission(requireContext(), Manifest.permission.READ_CONTACTS) &&
            filtered.isEmpty()
        binding.tvContactsEmpty.visibility = if (showEmpty) View.VISIBLE else View.GONE
    }

    private fun showContactDetailDialog(initialContact: ContactInfo) {
        val ctx = requireContext()
        var current = initialContact
        val dBinding = DialogContactDetailBinding.inflate(layoutInflater)
        val dialog = AlertDialog.Builder(ctx)
            .setView(dBinding.root)
            .create()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.CENTER)
        }

        fun bindHeader() {
            AvatarHelper.bind(
                tvInitials = dBinding.tvDetailAvatar,
                ivPhoto = dBinding.ivDetailPhoto,
                name = current.displayName,
                number = current.number,
                photoUri = current.photoThumbUri
            )
            dBinding.tvDetailName.text = current.displayName
            dBinding.tvDetailSub.text = buildString {
                if (current.isStarred) append("Favorite · ")
                append("${current.numbers.size} ${if (current.numbers.size == 1) "number" else "numbers"}")
            }
            dBinding.btnDetailStar.setImageResource(
                if (current.isStarred) R.drawable.ic_star else R.drawable.ic_star_outline
            )
        }

        bindHeader()

        dBinding.layoutDetailNumbers.removeAllViews()
        for (entry in current.numbers) {
            val row = ItemContactDetailNumberBinding.inflate(layoutInflater, dBinding.layoutDetailNumbers, false)
            row.tvDetailRowNumber.text = entry.number
            row.tvDetailRowLabel.text = entry.label
            row.btnDetailRowCall.setOnClickListener {
                dialog.dismiss()
                CallActionHelper.placeCall(ctx, entry.number)
            }
            row.btnDetailRowSms.setOnClickListener {
                CallActionHelper.openSms(ctx, entry.number)
            }
            row.btnDetailRowCopy.setOnClickListener {
                CallActionHelper.copyToClipboard(ctx, current.displayName, entry.number)
            }
            row.root.setOnClickListener {
                (activity as? MainActivity)?.openDialerWithNumber(entry.number)
                dialog.dismiss()
            }
            dBinding.layoutDetailNumbers.addView(row.root)
        }

        dBinding.btnDetailStar.setOnClickListener {
            dialog.dismiss()
            CallActionHelper.openContactInSystem(ctx, current.contactId, current.lookupKey, edit = true)
        }

        dBinding.btnDetailEdit.setOnClickListener {
            dialog.dismiss()
            CallActionHelper.openContactInSystem(ctx, current.contactId, current.lookupKey, edit = true)
        }
        dBinding.btnDetailClose.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private class FavoritesAdapter(
        private val onOpenDetail: (ContactInfo) -> Unit
    ) : RecyclerView.Adapter<FavoritesAdapter.VH>() {

        private val items = ArrayList<ContactInfo>()

        fun submit(list: List<ContactInfo>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        class VH(val b: ItemFavoriteChipBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemFavoriteChipBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val c = items[position]
            holder.b.tvFavName.text = c.displayName.substringBefore(' ')
            AvatarHelper.bind(
                tvInitials = holder.b.tvFavAvatar,
                ivPhoto = holder.b.ivFavPhoto,
                name = c.displayName,
                number = c.number,
                photoUri = c.photoThumbUri
            )
            holder.b.root.setOnClickListener { onOpenDetail(c) }
        }
    }
}

class ContactsListAdapter(
    private val onOpenDetail: (ContactInfo) -> Unit,
    private val onDial: (ContactInfo) -> Unit
) : RecyclerView.Adapter<ContactsListAdapter.VH>() {

    private val items = ArrayList<ContactInfo>()

    fun submit(list: List<ContactInfo>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    class VH(val b: ItemContactBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemContactBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val c = items[position]
        holder.b.tvContactName.text = c.displayName
        holder.b.tvContactNumber.text = if (c.numbers.size > 1) {
            "${c.number} · +${c.numbers.size - 1} more"
        } else {
            c.number
        }
        holder.b.ivContactStar.visibility = if (c.isStarred) View.VISIBLE else View.GONE
        AvatarHelper.bind(
            tvInitials = holder.b.tvContactAvatar,
            ivPhoto = holder.b.ivContactPhoto,
            name = c.displayName,
            number = c.number,
            photoUri = c.photoThumbUri
        )
        holder.b.root.setOnClickListener { onOpenDetail(c) }
        holder.b.btnCallContact.setOnClickListener { onDial(c) }
    }
}
