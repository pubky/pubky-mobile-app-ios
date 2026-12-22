package app.pubky.pictures

import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

/** How pictures are fetched: a client of their own, apart from the one that asks Nexus. */
object PictureHttp {
    /** iOS `ImageLoader`: 30 seconds without data. */
    const val TIMEOUT_SECONDS = 30L

    /**
     * Sends no cookies, credentials or `Referer`, and keeps no cookies. Follows no redirect, which could lead off the one
     * host pictures come from ([PictureUrls.allows]). Any answer but 200 is a failure here, before the image library sees
     * it: the library would write a 404 to its disk cache and answer with it from then on.
     */
    fun client(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .addInterceptor(PlainPictureRequests)
        .build()

    private object PlainPictureRequests : Interceptor {
        override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
            val request = chain.request().newBuilder().header("Accept", "image/*")
            for (name in listOf("Cookie", "Authorization", "Referer")) request.removeHeader(name)
            val response = chain.proceed(request.build())
            if (response.code != 200) {
                response.close()
                throw IOException("a picture was answered with ${response.code}")
            }
            return response
        }
    }
}
