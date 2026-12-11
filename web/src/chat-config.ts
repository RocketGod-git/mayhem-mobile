/**
 * Mayhem Chat settings, the one place they live on the web. The empty values are filled in once the Firebase and
 * Apple setup is finished. While a value a sign-in needs is empty, that button shows disabled with the line
 * "Chat sign-in is being set up". Never put made-up values here.
 */
export const CHAT_CONFIG = {
  /** Firebase Web API key of the wardrive-go-ff393 project. */
  apiKey: 'AIzaSyD5bHLbK4vRyNPrWaKEnY0Q4-2Ba-wxvtQ',
  /** Google OAuth web client id (Google Identity Services, id-token credential). */
  googleWebClientId: '773535295145-enhnc8os8535qvps5c0cacutjpljjo0e.apps.googleusercontent.com',
  /** Sign in with Apple Services ID (web and Android). */
  appleServicesId: 'com.rocketgod.mayhem.web',
  /** Where Apple sends the sign-in back to (the page ships with the web app). */
  appleRedirect: 'https://rocketgod.dev/mayhem-mobile/apple-callback.html',
  /** The Realtime Database; everything Chat reads and writes is under /mm_chat. */
  dbUrl: 'https://wardrive-go-ff393-default-rtdb.firebaseio.com',
};

export type ChatConfig = typeof CHAT_CONFIG;
