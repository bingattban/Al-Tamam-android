package com.altamam.app.databinding
import android.view.View
import android.widget.TextView
import android.widget.EditText
import android.content.Context
class ActivityLoginBinding {
    val root = View()
    val btnLocalSetup = TextView(Context())
    val btnLogin = TextView(Context())
    val tvError = TextView(Context())
    val tvLocalHint = TextView(Context())
    val etUsername = EditText(Context())
    val etPassword = EditText(Context())
    companion object { fun inflate(inflater: Any) = ActivityLoginBinding() }
}
