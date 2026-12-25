package com.cloudsync.backup.data.storage

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Shared base [OkHttpClient] so WebDAV and S3 clients reuse one connection pool and dispatcher
 * thread pool instead of leaking a fresh executor per client instance.
 *
 * Uses bounded per-operation socket timeouts (60s read/write) rather than `0` (infinite): a
 * streaming 5GB transfer keeps resetting the timer on every 64KB chunk, while a half-open
 * dead TCP socket after a Wi-Fi/cellular switch fails cleanly after 60s instead of hanging forever.
 */
object HttpClients {
    val shared: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
