package com.altamam.app.security

import com.altamam.app.model.UserRole
import java.util.UUID

/** Presentation/preflight only. All protected actions require a fresh server decision.
 * No cached data or local role can grant access in hosted mode. */
internal object CloudEditPolicy {
    enum class Access { LOCAL_TEST, SERVER_REQUIRED, HOSTED_ALLOWED }
    fun access(localTest: Boolean, connected: Boolean, serverSessionConfirmed: Boolean): Access = when {
        localTest -> Access.LOCAL_TEST
        connected && serverSessionConfirmed -> Access.HOSTED_ALLOWED
        else -> Access.SERVER_REQUIRED
    }

    fun canOverride(actor: UserRole, previous: UserRole?): Boolean = previous != null && when (actor) {
        UserRole.SUPER_ADMIN -> true
        UserRole.ADMIN -> previous == UserRole.SUPERVISOR
        UserRole.SUPERVISOR -> false
    }

    fun label(role: UserRole?): String = when (role) {
        UserRole.SUPER_ADMIN -> "الإدارة العامة"
        UserRole.ADMIN -> "الإدارة العادية"
        UserRole.SUPERVISOR -> "مشرف"
        null -> "غير محددة"
    }

    /** Values must come from an authenticated response, not from editable local records. */
    data class Conflict(
        val ticketId: UUID,
        val currentRevision: Long,
        val previousRole: UserRole?,
        val operationLabel: String,
        val serverAllowsOverride: Boolean
    ) {
        init { require(currentRevision > 0 && operationLabel.isNotBlank()) }
        fun message(actor: UserRole): String {
            val description = "قام مستخدم بصفة ${label(previousRole)} بتعديل الأمر: $operationLabel واعتماده أثناء قيامك بالتعديل."
            return if (mayConfirm(actor)) "$description هل تريد اعتماد تعديلك بدلا من التعديل المعتمد؟"
            else "$description لا تسمح صلاحياتك بتجاوز هذا التعديل. يرجى تحديث البيانات."
        }
        fun mayConfirm(actor: UserRole) = serverAllowsOverride && canOverride(actor, previousRole)
    }
}
