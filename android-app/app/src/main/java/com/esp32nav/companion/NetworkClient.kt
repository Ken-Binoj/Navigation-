package com.esp32nav.companion

import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.dnsoverhttps.DnsOverHttps

object NetworkClient {
    private val dnsBootstrapClient = OkHttpClient.Builder()
        .fastFallback(true)
        .dns(Dns.SYSTEM)
        .build()

    private val dnsOverHttps = DnsOverHttps.Builder()
        .client(dnsBootstrapClient)
        .url("https://cloudflare-dns.com/dns-query".toHttpUrl())
        .includeIPv6(true)
        .build()

    val shared: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .fastFallback(true)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                try {
                    dnsOverHttps.lookup(hostname)
                } catch (_: IOException) {
                    Dns.SYSTEM.lookup(hostname)
                }
        })
        .build()
}
