/*
 * FlightIntel for Pilots
 *
 * Copyright 2026 Nadeem Hasan <nhasan@nadmm.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.nadmm.nms

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.zip.GZIPInputStream

/**
 * The FAA NOTAM Management Service (NMS) API:
 *
 * - `POST /v1/auth/token`: an OAuth 2 bearer token for the client credentials
 * - `GET /nmsapi/v1/notams/il`: every current NOTAM, as gzipped AIXM 5.1
 * - `GET /nmsapi/v1/notams?lastUpdatedDate=…`: those changed since then, as GeoJSON
 *
 * It keeps to about one request a second, as staging allows; retries server
 * and network errors; and gets a new token once on a 401. How often to poll
 * and load everything, which production limits, is the [Syncer]'s to keep to.
 */
class NmsClient(
    private val baseUrl: String,
    private val clientId: String,
    private val clientSecret: String,
    private val clock: Clock = Clock.systemUTC(),
    private val minRequestGap: Duration = Duration.ofMillis(1100),
    private val retryDelay: Duration = Duration.ofSeconds(2),
) {
    private val log = LoggerFactory.getLogger(NmsClient::class.java)
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(30))
        // By hand, so the token goes only to NMS's own host
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    private var token: String? = null
    private var tokenExpires: Instant = Instant.EPOCH
    private var lastRequest: Instant = Instant.EPOCH

    class HttpException(val status: Int, message: String) : IOException(message)

    /** The NOTAMs changed since [since], as the NMS GeoJSON response body. */
    fun changesSince(since: Instant): String {
        val date = URLEncoder.encode(DateTimeFormatter.ISO_INSTANT.format(since), StandardCharsets.UTF_8)
        val response = authorized(
            "$baseUrl/nmsapi/v1/notams?lastUpdatedDate=$date",
            mapOf("nmsResponseFormat" to "GEOJSON", "Accept" to "application/json"),
            Duration.ofMinutes(5),
            HttpResponse.BodyHandlers.ofString(),
        )
        return response.body()
    }

    /**
     * Every current NOTAM, as an AIXM stream to read and close; ungzipped
     * when it comes gzipped.
     *
     * NMS hands the file over from `/nmsapi/v1/content/{token}`, by a redirect
     * or by naming it in a JSON reply, and that endpoint needs the bearer
     * token too. The token goes only to NMS's own host, never on to another,
     * such as a signed storage URL.
     */
    fun fullLoad(): InputStream {
        var response = authorized(
            "$baseUrl/nmsapi/v1/notams/il?allowRedirect=true",
            emptyMap(),
            Duration.ofMinutes(30),
            HttpResponse.BodyHandlers.ofInputStream(),
            allowRedirect = true,
        )
        repeat(MAX_REDIRECTS) {
            val next = contentLocation(response)
                ?: return ungzipped(BufferedInputStream(response.body(), 64 * 1024))
            response.body().close()
            log.info("Full load is at {}{}", next.host, if (isNmsHost(next)) ", with the token" else "")
            val request = HttpRequest.newBuilder(next).timeout(Duration.ofMinutes(30)).GET()
            if (isNmsHost(next)) request.header("Authorization", "Bearer ${token()}")
            response = withRetries { send(request.build(), HttpResponse.BodyHandlers.ofInputStream()) }
            check(response, allowRedirect = true)
        }
        throw HttpException(response.statusCode(), "Too many redirects")
    }

    /**
     * Where [response] says the full load is, from a redirect or a JSON reply
     * naming it, or null when it's the file itself. The JSON reply's body is
     * read; any other is left to read.
     */
    private fun contentLocation(response: HttpResponse<InputStream>): URI? {
        if (response.statusCode() in 300..399) {
            val location = response.headers().firstValue("Location").orElseThrow {
                HttpException(response.statusCode(), "Redirect without a Location")
            }
            return response.uri().resolve(location)
        }
        val type = response.headers().firstValue("Content-Type").orElse("")
        if (!type.contains("json", ignoreCase = true)) return null
        val body = response.body().use { it.readNBytes(MAX_JSON_REPLY).decodeToString() }
        val url = runCatching {
            ((json.parseToJsonElement(body).jsonObject["data"] as? JsonObject)?.get("url") as? JsonPrimitive)?.contentOrNull
        }.getOrNull() ?: throw IOException("Full load reply names no file: ${body.take(300)}")
        return contentUri(url)
    }

    /**
     * [url] as NMS gives it: absolute, from the host's root (/nmsapi/v1/...),
     * or from the API's base (/v1/...), as its OpenAPI examples show it.
     */
    private fun contentUri(url: String): URI = when {
        url.startsWith("http://") || url.startsWith("https://") -> URI(url.trim())
        url.startsWith("/nmsapi/") -> URI(baseUrl).resolve(url.trim())
        else -> URI("$baseUrl/nmsapi/").resolve(url.trim().removePrefix("/"))
    }

    /** True for NMS's own host, which is given the bearer token. */
    private fun isNmsHost(uri: URI): Boolean {
        val base = URI(baseUrl)
        fun port(u: URI) = if (u.port != -1) u.port else if (u.scheme == "https") 443 else 80
        return uri.scheme.equals(base.scheme, ignoreCase = true)
            && uri.host.equals(base.host, ignoreCase = true) && port(uri) == port(base)
    }

    private fun ungzipped(input: BufferedInputStream): InputStream {
        input.mark(2)
        val b1 = input.read()
        val b2 = input.read()
        input.reset()
        return if (b1 == 0x1f && b2 == 0x8b) GZIPInputStream(input, 64 * 1024) else input
    }

    /** GETs [url] with a bearer token, getting a new one once if NMS rejects it. */
    private fun <T> authorized(
        url: String,
        headers: Map<String, String>,
        timeout: Duration,
        handler: HttpResponse.BodyHandler<T>,
        allowRedirect: Boolean = false,
    ): HttpResponse<T> {
        for (attempt in 1..2) {
            val builder = HttpRequest.newBuilder(URI(url)).timeout(timeout).GET()
                .header("Authorization", "Bearer ${token()}")
            headers.forEach { (k, v) -> builder.header(k, v) }
            val response = withRetries { send(builder.build(), handler) }
            if (response.statusCode() == 401 && attempt == 1) {
                log.warn("NMS rejected the token; getting a new one")
                discard(response)
                token = null
                continue
            }
            check(response, allowRedirect)
            return response
        }
        error("unreachable")
    }

    @Synchronized
    private fun token(): String {
        val now = clock.instant()
        token?.let { if (now.isBefore(tokenExpires.minus(TOKEN_MARGIN))) return it }
        val basic = Base64.getEncoder().encodeToString("$clientId:$clientSecret".toByteArray())
        val request = HttpRequest.newBuilder(URI("$baseUrl/v1/auth/token"))
            .timeout(Duration.ofMinutes(1))
            .header("Authorization", "Basic $basic")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials"))
            .build()
        val response = withRetries { send(request, HttpResponse.BodyHandlers.ofString()) }
        check(response)
        val body = json.parseToJsonElement(response.body()).jsonObject
        val accessToken = (body["access_token"] as? JsonPrimitive)?.contentOrNull
            ?: throw IOException("NMS token response has no access_token")
        // NMS gives expires_in as a string of seconds
        val expiresIn = (body["expires_in"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 1800
        token = accessToken
        tokenExpires = now.plusSeconds(expiresIn)
        log.info("Got an NMS token, good for {} minutes", expiresIn / 60)
        return accessToken
    }

    /** Retries [request] on network errors and server errors, waiting longer each time. */
    private fun <T> withRetries(request: () -> HttpResponse<T>): HttpResponse<T> {
        var delay = retryDelay
        for (attempt in 1..MAX_ATTEMPTS) {
            try {
                val response = request()
                if (response.statusCode() < 500 || attempt == MAX_ATTEMPTS) return response
                log.warn("NMS answered {}; trying again in {}s", response.statusCode(), delay.seconds)
                discard(response)
            } catch (e: IOException) {
                if (attempt == MAX_ATTEMPTS) throw e
                log.warn("NMS request failed ({}); trying again in {}s", e.message, delay.seconds)
            }
            Thread.sleep(delay.toMillis())
            delay = delay.multipliedBy(2)
        }
        error("unreachable")
    }

    /** Sends [request], spacing requests out to keep to the rate limit. */
    private fun <T> send(request: HttpRequest, handler: HttpResponse.BodyHandler<T>): HttpResponse<T> {
        synchronized(this) {
            val wait = Duration.between(clock.instant(), lastRequest.plus(minRequestGap))
            if (!wait.isNegative) Thread.sleep(wait.toMillis())
            lastRequest = clock.instant()
        }
        val started = System.nanoTime()
        val response = http.send(request, handler)
        log.debug("{} {}{} answered {} in {} ms", request.method(), request.uri().host, loggedPath(request.uri()),
            response.statusCode(), (System.nanoTime() - started) / 1_000_000)
        return response
    }

    /** [uri]'s path and query, without the content token, which fetches a full load */
    private fun loggedPath(uri: URI): String {
        val path = uri.rawPath.replace(Regex("(/content/)[^/]+"), "$1…")
        return if (uri.rawQuery != null) "$path?${uri.rawQuery}" else path
    }

    private fun check(response: HttpResponse<*>, allowRedirect: Boolean = false) {
        if (response.statusCode() in 200..299) return
        if (allowRedirect && response.statusCode() in 300..399) return
        val body = when (val b = response.body()) {
            is String -> b
            is InputStream -> b.use { it.readNBytes(500).decodeToString() }
            else -> ""
        }
        throw HttpException(response.statusCode(), "NMS answered ${response.statusCode()} for ${response.uri().path}: ${body.take(500)}")
    }

    private fun discard(response: HttpResponse<*>) {
        (response.body() as? InputStream)?.close()
    }

    companion object {
        private const val MAX_ATTEMPTS = 3
        private const val MAX_REDIRECTS = 5
        // More than a JSON reply naming the file needs
        private const val MAX_JSON_REPLY = 64 * 1024
        private val TOKEN_MARGIN = Duration.ofMinutes(5)
    }
}
