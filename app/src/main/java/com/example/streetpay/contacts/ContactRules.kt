package com.example.streetpay.contacts

import com.example.streetpay.actions.Validation

/** Pure rules for saved contacts (unit tested). */
object ContactRules {
    /**
     * The saved contact that already uses [phone] in the same list, if any (ignoring the one being
     * edited). Numbers are compared in normalised form, so "+233 24 123 4567" equals "0241234567".
     * Recipients and agents are separate lists: the same number may appear once in each.
     */
    fun duplicateOf(
        phone: String,
        kind: ContactKind,
        saved: List<ContactEntity>,
        editingId: Long? = null
    ): ContactEntity? {
        val normalized = Validation.normalizePhone(phone) ?: return null
        return saved.firstOrNull { it.kind == kind.name && it.phone == normalized && it.id != editingId }
    }
}
