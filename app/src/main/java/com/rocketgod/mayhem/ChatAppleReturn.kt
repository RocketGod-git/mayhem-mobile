package com.rocketgod.mayhem

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.rocketgod.mayhem.core.chat.Chat

/**
 * Where Sign in with Apple comes back (mayhemchat://apple#id_token=...&state=...): hands the fragment to Chat, then
 * brings Mayhem back to the front, which closes the Custom Tab that sat over it.
 */
class ChatAppleReturn : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Chat.init(this)
        Chat.onAppleReturn(intent?.data)
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}
