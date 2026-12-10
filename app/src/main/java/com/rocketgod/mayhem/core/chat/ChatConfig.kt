package com.rocketgod.mayhem.core.chat

/**
 * Mayhem Chat's settings, the one place they live on Android. Empty until the Firebase and Apple setup is done;
 * while a value a sign-in needs is empty, that button stays off with "Chat sign-in is being set up".
 */
object ChatConfig {
    /** Firebase Web API key (project wardrive-go-ff393). */
    const val apiKey = ""
    /** Google OAuth web client id: Credential Manager's serverClientId, so the id token is for Firebase. */
    const val googleWebClientId = ""
    /** Sign in with Apple Services ID (web and Android). */
    const val appleServicesId = ""
    /** Apple's redirect page; it forwards to mayhemchat://apple with the fragment. */
    const val appleRedirect = "https://rocketgod.dev/mayhem-mobile/apple-callback.html"

    const val dbUrl = "https://wardrive-go-ff393-default-rtdb.firebaseio.com"
    const val root = "mm_chat"

    val googleReady: Boolean get() = apiKey.isNotEmpty() && googleWebClientId.isNotEmpty()
    val appleReady: Boolean get() = apiKey.isNotEmpty() && appleServicesId.isNotEmpty() && appleRedirect.isNotEmpty()

    const val SETTING_UP = "Chat sign-in is being set up"
}
