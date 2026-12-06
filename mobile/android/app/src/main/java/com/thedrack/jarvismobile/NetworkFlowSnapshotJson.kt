package com.thedrack.jarvismobile

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/** Builds the bounded, consent-gated JSON projection shared by local metadata transports. */
internal object NetworkFlowSnapshotJson {
    fun build(context: Context): JSONObject {
        val appContext = context.applicationContext
        val preferences = appContext.getSharedPreferences("jarvis_session", Context.MODE_PRIVATE)
        val flowConsent = preferences.getBoolean("vpn_flow_sharing_enabled", false)
        val payloadConsent = flowConsent &&
            preferences.getBoolean("vpn_payload_metadata_enabled", false)
        val runtime = VpnStateDetector.detect(
            appContext,
            jarvisVpnActive = JarvisVpnService.isRunning
        )
        val report = NetworkFlowSnapshotPayload.build(
            runtime = runtime,
            flowSharingEnabled = flowConsent,
            payloadMetadataEnabled = payloadConsent,
            flows = if (flowConsent) JarvisVpnService.currentFlows() else emptyList(),
            packageVersion = { packageName ->
                try {
                    val info = if (Build.VERSION.SDK_INT >= 33) {
                        appContext.packageManager.getPackageInfo(
                            packageName,
                            android.content.pm.PackageManager.PackageInfoFlags.of(0)
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        appContext.packageManager.getPackageInfo(packageName, 0)
                    }
                    PackageVersionSnapshot(
                        versionName = info.versionName.orEmpty(),
                        versionCode = if (Build.VERSION.SDK_INT >= 28) {
                            info.longVersionCode
                        } else {
                            @Suppress("DEPRECATION")
                            info.versionCode.toLong()
                        }
                    )
                } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                    null
                } catch (_: RuntimeException) {
                    null
                }
            }
        )
        val flows = JSONArray().apply {
            report.flows.forEach { entry ->
                val flow = entry.flow
                put(JSONObject()
                    .put("flow_id", flow.flowId)
                    .put("protocol", flow.protocol)
                    .put("local_ip", flow.localIp)
                    .put("local_port", flow.localPort)
                    .put("remote_ip", flow.remoteIp)
                    .put("remote_port", flow.remotePort)
                    .put("uid", flow.uid ?: JSONObject.NULL)
                    .put("package_names", JSONArray(flow.packageNames.take(2)))
                    .put("app_label", flow.appLabel ?: JSONObject.NULL)
                    .put("attribution_status", flow.attributionStatus)
                    .put("first_seen_at", flow.firstSeenAt)
                    .put("last_seen_at", flow.lastSeenAt)
                    .put("tx_packets", flow.txPackets)
                    .put("tx_bytes", flow.txBytes)
                    .put("rx_packets", flow.rxPackets)
                    .put("rx_bytes", flow.rxBytes)
                    .put("closed", flow.closed)
                    .put("package_versions", JSONArray().apply {
                        entry.packageVersions.forEach { (name, version) ->
                            put(JSONObject()
                                .put("package_name", name)
                                .put("version_name", version.versionName)
                                .put("version_code", version.versionCode))
                        }
                    })
                    .put("protocol_observations", JSONArray().apply {
                        entry.protocolObservations.forEach { observation ->
                            put(JSONObject()
                                .put("kind", observation.kind)
                                .put("value", observation.value)
                                .put("source", observation.source))
                        }
                    }))
            }
        }
        return JSONObject()
            .put("available", true)
            .put("vpn_transport_active", report.vpnTransportActive)
            .put("jarvis_vpn_active", report.jarvisVpnActive)
            .put("tailscale_installed", report.tailscaleInstalled)
            .put("capture_owner", report.captureOwner)
            .put("capture_reason", report.captureReason)
            .put("flow_metadata_opt_in", report.flowMetadataOptIn)
            .put("payload_metadata_opt_in", report.payloadMetadataOptIn)
            .put("flow_count", flows.length())
            .put("flows", flows)
    }
}
