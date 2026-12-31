// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
// Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
// Copyright (C) 2026 DroidDeck contributors.

package org.droidlinux.app.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.InetAddress

/**
 * Dynamically mirrors Android's active DNS resolvers and hostname into the
 * guest rootfs (`/etc/resolv.conf` and `/etc/hosts`) whenever connectivity
 * changes across Wi-Fi, cellular, or VPN links.
 */
class LinuxNetworkLinkComponent(
    context: Context,
    private val rootDir: File,
) {
    private val appContext = context.applicationContext
    private val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val lock = Any()
    private var callback: ConnectivityManager.NetworkCallback? = null

    /** Immediately publish the current active network's DNS servers and `/etc/hosts`. */
    fun publishNow() {
        val active = connectivity.activeNetwork
        val linkProps = active?.let { runCatching { connectivity.getLinkProperties(it) }.getOrNull() }
        synchronized(lock) {
            writeResolverAndHosts(linkProps)
        }
    }

    /** Start monitoring default network link-property changes. */
    fun start() {
        publishNow()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                synchronized(lock) {
                    writeResolverAndHosts(linkProperties)
                }
            }

            override fun onLost(network: Network) {
                publishNow()
            }
        }
        synchronized(lock) {
            if (callback != null) return
            callback = cb
        }
        runCatching { connectivity.registerDefaultNetworkCallback(cb) }
            .onFailure { Log.w(TAG, "Could not register network callback: ${it.message}") }
    }

    /** Stop monitoring network changes. */
    fun stop() {
        val cb = synchronized(lock) { callback.also { callback = null } } ?: return
        runCatching { connectivity.unregisterNetworkCallback(cb) }
    }

    private fun writeResolverAndHosts(linkProperties: LinkProperties?) {
        val etcDir = File(rootDir, "etc")
        if (!etcDir.isDirectory) return

        val dnsServers = extractDnsAddresses(linkProperties?.dnsServers.orEmpty())
        val resolvContent = buildResolvConf(dnsServers)
        val hostsContent = buildHostsFile(DroidLinuxPrefs.hostname(appContext))

        runCatching { atomicWrite(File(etcDir, "resolv.conf"), resolvContent) }
            .onFailure { Log.w(TAG, "Failed to update resolv.conf: ${it.message}") }
        runCatching { atomicWrite(File(etcDir, "hosts"), hostsContent) }
            .onFailure { Log.w(TAG, "Failed to update hosts: ${it.message}") }
    }

    companion object {
        private const val TAG = "LinuxNetworkLink"
        private val FALLBACK_DNS = listOf("1.1.1.1", "8.8.8.8")

        internal fun extractDnsAddresses(addresses: List<InetAddress>): List<String> {
            val cleaned = addresses
                .filter { !it.isLinkLocalAddress && !it.isAnyLocalAddress && !it.isLoopbackAddress }
                .mapNotNull { it.hostAddress?.substringBefore('%') }
                .distinct()
            return cleaned.ifEmpty { FALLBACK_DNS }
        }

        internal fun buildResolvConf(dnsServers: List<String>): String = buildString {
            append("# Managed dynamically by DroidLinux LinuxNetworkLinkComponent\n")
            dnsServers.forEach { server ->
                append("nameserver ").append(server).append('\n')
            }
            append("options timeout:2 attempts:2\n")
        }

        internal fun buildHostsFile(hostname: String): String {
            val safeHost = hostname.trim().ifEmpty { "droidlinux" }
            return buildString {
                append("127.0.0.1 localhost\n")
                append("127.0.1.1 ").append(safeHost).append('\n')
                append("::1 localhost ip6-localhost ip6-loopback\n")
            }
        }

        @Throws(IOException::class)
        private fun atomicWrite(target: File, content: String) {
            if (target.isFile && runCatching { target.readText() == content }.getOrDefault(false)) return
            val tmp = File(target.parentFile, ".${target.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            tmp.setReadable(true, false)
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw IOException("Failed to replace ${target.path}")
            }
        }
    }
}
