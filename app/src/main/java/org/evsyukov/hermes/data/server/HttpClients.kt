package org.evsyukov.hermes.data.server

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

fun baseClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(120, TimeUnit.SECONDS)
    .writeTimeout(120, TimeUnit.SECONDS)
    // The chat socket stays open for hours; pings notice a dead network before the user does.
    .pingInterval(20, TimeUnit.SECONDS)
    .build()
