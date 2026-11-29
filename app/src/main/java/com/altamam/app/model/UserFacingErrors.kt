package com.altamam.app.model

/** Expose only deliberate business errors, never SQL, file paths or exception internals. */
object UserFacingErrors {
    fun message(error: Throwable, fallback: String): String =
        if (error is DomainException) error.message?.takeIf { it.isNotBlank() } ?: fallback else fallback
}
