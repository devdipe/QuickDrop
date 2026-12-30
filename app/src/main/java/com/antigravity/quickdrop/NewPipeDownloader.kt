package com.antigravity.quickdrop

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.io.IOException

class NewPipeDownloader(private val client: OkHttpClient) : Downloader() {

    companion object {
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
    }

    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: Request): Response {
        val httpMethod = request.httpMethod()
        val url = request.url()
        val headers = request.headers()
        val dataToSend = request.dataToSend()

        val contentType = headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value
            ?.firstOrNull()
            ?.toMediaTypeOrNull()

        val requestBody = when {
            dataToSend != null -> dataToSend.toRequestBody(contentType)
            httpMethod.equals("POST", ignoreCase = true) -> ByteArray(0).toRequestBody(contentType)
            else -> null
        }

        val okReqBuilder = okhttp3.Request.Builder()
            .method(httpMethod, requestBody)
            .url(url)
            .header("User-Agent", DEFAULT_USER_AGENT)

        headers.forEach { (headerName, headerValues) ->
            if (headerValues.size > 1) {
                okReqBuilder.removeHeader(headerName)
                headerValues.forEach { okReqBuilder.addHeader(headerName, it) }
            } else if (headerValues.size == 1) {
                okReqBuilder.header(headerName, headerValues[0])
            }
        }

        var lastIo: IOException? = null
        for (attempt in 0..1) {
            try {
                val response = client.newCall(okReqBuilder.build()).execute()
                response.use { resp ->
                    if (resp.code == 429) {
                        throw ReCaptchaException("reCaptcha Challenge requested", url)
                    }
                    val bodyString = resp.body?.string()
                    val latestUrl = resp.request.url.toString()
                    return Response(
                        resp.code,
                        resp.message,
                        resp.headers.toMultimap(),
                        bodyString,
                        latestUrl
                    )
                }
            } catch (e: ReCaptchaException) {
                throw e
            } catch (e: IOException) {
                lastIo = e
                if (attempt == 0) {
                    try {
                        Thread.sleep(350L)
                    } catch (_: InterruptedException) {
                    }
                }
            }
        }
        throw lastIo ?: IOException("Network request failed for $url")
    }
}
