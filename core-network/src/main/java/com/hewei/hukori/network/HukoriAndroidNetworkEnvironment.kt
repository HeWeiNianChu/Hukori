package com.hewei.hukori.network

import android.content.Context
import android.net.*
import android.os.Parcel
import android.security.NetworkSecurityPolicy
import com.hewei.hukori.model.*
import okhttp3.Dns
import java.io.Closeable
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector

/** Per-request route binding; never changes process binding, VPN configuration or global proxy. */
class HukoriAndroidNetworkEnvironment(private val context:Context,private val hostIdentity:HukoriNetworkIdentity,
    private val networkChanged:()->Unit = {}) : HukoriNetworkEnvironment,Closeable {
    private val connectivity=context.getSystemService(ConnectivityManager::class.java)
    // One bounded initialization snapshot on the owned preparation worker, then real callbacks.
    private val revisions=HukoriNetworkRevisions<NetworkCapabilities,LinkProperties>(connectivity.allNetworks.mapNotNull { network ->
        val capabilities=connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
        if(!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))return@mapNotNull null
        network.networkHandle to (NetworkCapabilities(capabilities) to connectivity.getLinkProperties(network)?.let(::snapshotLinks))
    }.toMap())
    override val identity="${android.os.Process.myUid()}:${hostIdentity.name}"
    override val cacheDirectory=File(context.cacheDir,"hukori-http")
    private val observer=object:ConnectivityManager.NetworkCallback() {
        private fun changed(actual:Boolean) { if(actual)runCatching { networkChanged() } }
        override fun onAvailable(network:Network)=changed(revisions.available(network.networkHandle))
        override fun onLost(network:Network)=changed(revisions.lost(network.networkHandle))
        override fun onCapabilitiesChanged(network:Network,capabilities:NetworkCapabilities)=
            changed(revisions.capabilities(network.networkHandle,NetworkCapabilities(capabilities)))
        override fun onLinkPropertiesChanged(network:Network,properties:LinkProperties)=
            changed(revisions.links(network.networkHandle,snapshotLinks(properties)))
    }
    private var registered=false
    init {
        // This constructor is called on an owned I/O worker, not SystemUI/Binder/main.
        connectivity.registerNetworkCallback(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),observer)
        registered=true
    }
    override fun route(profile:HukoriNetworkProfile):HukoriRouteBinding {
        if(profile.identity!=hostIdentity)throw HukoriNetworkException("IDENTITY","网络身份与实际后端不符")
        val active=connectivity.activeNetwork
        fun eligible(network:Network):Boolean {
            val caps=connectivity.getNetworkCapabilities(network) ?: return false
            if(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))return false
            return when(profile.route) { HukoriNetworkRoute.SYSTEM -> network==active; HukoriNetworkRoute.VPN -> caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN); HukoriNetworkRoute.DIRECT -> !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) }
        }
        val selected=active?.takeIf(::eligible) ?: if(profile.route==HukoriNetworkRoute.SYSTEM)null else connectivity.allNetworks.filter(::eligible).sortedBy { it.networkHandle }.firstOrNull()
        val network=selected ?: throw HukoriNetworkException("NETWORK_UNAVAILABLE","所选网络对当前身份不可用；未改用其他路线")
        val proxyInfo=if(profile.route==HukoriNetworkRoute.SYSTEM)connectivity.defaultProxy else connectivity.getLinkProperties(network)?.httpProxy
        var selector:ProxySelector?=null
        val proxy=if(profile.proxy.mode!=HukoriProxyMode.SYSTEM)null else when {
            proxyInfo==null -> Proxy.NO_PROXY
            proxyInfo.pacFileUrl!=Uri.EMPTY -> {
                if(profile.route!=HukoriNetworkRoute.SYSTEM)throw HukoriNetworkException("PAC_ROUTE","指定网络暂不接受 PAC 代理；请选择手动 HTTP 代理或不使用 HTTP 代理")
                selector=ProxySelector.getDefault()
                null
            }
            proxyInfo.host.isNullOrBlank() -> Proxy.NO_PROXY
            else -> {
                selector=HukoriStaticProxySelector(Proxy(Proxy.Type.HTTP,InetSocketAddress.createUnresolved(proxyInfo.host,proxyInfo.port)),
                    proxyInfo.exclusionList.toList())
                null
            }
        }
        return HukoriRouteBinding("${network.networkHandle}:${revisions.revision(network.networkHandle)}:${proxyInfo?.toString().orEmpty()}",network.socketFactory,
            Dns { hostname -> network.getAllByName(hostname).toList() },proxy,selector)
    }
    override fun cleartextAllowed(host:String)=NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host)
    override fun openInput(location:String)=if(location.startsWith("content://"))requireNotNull(context.contentResolver.openInputStream(Uri.parse(location)))else File(location).inputStream()
    // The LinkProperties copy constructor is @SystemApi, not public SDK. Parceling is
    // its public snapshot contract; it also strips fields not safe to forward.
    private fun snapshotLinks(value:LinkProperties):LinkProperties {
        val parcel=Parcel.obtain()
        return try { value.writeToParcel(parcel,0);parcel.setDataPosition(0);LinkProperties.CREATOR.createFromParcel(parcel) }
        finally { parcel.recycle() }
    }
    override fun close() { revisions.close(); if(registered) { connectivity.unregisterNetworkCallback(observer); registered=false } }
}
