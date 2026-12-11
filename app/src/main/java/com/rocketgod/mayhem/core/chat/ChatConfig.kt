package com.rocketgod.mayhem.core.chat

/**
 * Mayhem Chat's settings, the one place they live on Android. Empty until the Firebase and Apple setup is done;
 * while a value a sign-in needs is empty, that button stays off with "Chat sign-in is being set up".
 */
object ChatConfig {
    /** Firebase Web API key (project wardrive-go-ff393). */
    const val apiKey = "AIzaSyD5bHLbK4vRyNPrWaKEnY0Q4-2Ba-wxvtQ"
    /** Google OAuth web client id: Credential Manager's serverClientId, so the id token is for Firebase. */
    const val googleWebClientId = "773535295145-enhnc8os8535qvps5c0cacutjpljjo0e.apps.googleusercontent.com"
    /** Sign in with Apple Services ID (web and Android). */
    const val appleServicesId = "com.rocketgod.mayhem.web"
    /** Apple's redirect page; it forwards to mayhemchat://apple with the fragment. */
    const val appleRedirect = "https://rocketgod.dev/mayhem-mobile/apple-callback.html"

    const val dbUrl = "https://wardrive-go-ff393-default-rtdb.firebaseio.com"
    const val root = "mm_chat"

    val googleReady: Boolean get() = apiKey.isNotEmpty() && googleWebClientId.isNotEmpty()
    val appleReady: Boolean get() = apiKey.isNotEmpty() && appleServicesId.isNotEmpty() && appleRedirect.isNotEmpty()

    const val SETTING_UP = "Chat sign-in is being set up"
}
