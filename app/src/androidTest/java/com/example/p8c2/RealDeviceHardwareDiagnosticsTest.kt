package com.example.p8c2

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.quantchat.diagnostics.DiagnosticEventQuery
import com.quantchat.diagnostics.DiagnosticMetricId
import com.quantchat.diagnostics.DiagnosticMetricQuery
import com.quantchat.diagnostics.DiagnosticSubsystem
import com.quantchat.engine.core.VulkanProbeStatus
import com.quantchat.engine.vulkan.VulkanNativeBridge
import com.quantchat.hardware.CpuTopologyParser
import com.quantchat.hardware.ProcessMemoryProbe
import com.quantchat.hardware.ThermalSeverity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * TASK 6: Real Device Hardware Diagnostics Tests.
 * Uses real Android APIs, sysfs topology reads, ProcessMemoryProbe, VulkanNativeBridge,
 * and PowerManager Thermal API without hardcoded expectations or fake device responses.
 */
@RunWith(AndroidJUnit4::class)
class RealDeviceHardwareDiagnosticsTest {

    private lateinit var context: Context
    private lateinit var harness: DeviceRuntimeHarness

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        harness = DeviceRuntimeHarness(context, "task6_hardware")
    }

    @After
    fun tearDown() {
        harness.close()
    }

    @Test
    fun probeCollectsRealDeviceModelOsAbiCpuTopologyMemoryVulkanAndThermalApis() = runBlocking {
        val orchestrator = harness.createRealOrchestrator()
        orchestrator.initialize()

        val profile = orchestrator.refreshDiagnostics()
        val live = profile.liveMetrics
        val procMem = ProcessMemoryProbe.sample(context)
        val sysfsTopology = CpuTopologyParser.probeFromSysfs()
        val vkProbe = VulkanNativeBridge.probeVulkanCapabilities()

        // 1. Device model & OS version
        assertFalse(profile.deviceModel.isBlank())
        assertEquals(Build.VERSION.RELEASE ?: "unknown", profile.androidVersion)
        assertEquals(Build.VERSION.SDK_INT, profile.androidSdkInt)

        // 2. CPU ABI & architecture flags
        assertTrue(profile.supportedAbis.isNotEmpty())
        assertFalse(profile.primaryAbi.isBlank())
        assertTrue(profile.supportedAbis.contains(profile.primaryAbi))

        // 3. Available CPU cores & sysfs topology (graceful handling of sysfs permission restrictions)
        val runtimeCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        assertTrue(profile.cpuClusters.totalCores >= 1)
        assertTrue(profile.cpuClusters.onlineCores >= 1)
        assertTrue(sysfsTopology.totalCores >= runtimeCores || sysfsTopology.sysfsRestricted)
        val coreFrequencies = profile.cpuClusters.cores.mapNotNull { it.maxFreqKhz ?: it.currentFreqKhz ?: it.minFreqKhz }
        if (!profile.cpuClusters.sysfsRestricted && profile.cpuClusters.cores.isNotEmpty()) {
            assertTrue(
                "Expected at least one readable sysfs cpufreq metric when sysfs is accessible",
                coreFrequencies.isNotEmpty() || profile.cpuClusters.topologyLabel.isNotBlank()
            )
        }

        // 4. Memory telemetry (system & process memory)
        assertTrue("Expected positive total system RAM MB", live.totalRamMb > 0L)
        assertTrue("Expected non-negative available system RAM MB", live.availableRamMb >= 0L)
        assertTrue("Expected available RAM <= total RAM", live.availableRamMb <= live.totalRamMb)
        assertTrue("Expected non-negative native heap MB", procMem.nativeHeapAllocatedMb >= 0L)
        assertTrue("Expected non-negative process RSS/PSS footprint MB", procMem.effectiveProcessFootprintMb >= 0L)

        // 5. Vulkan device properties & heaps
        if (VulkanNativeBridge.isLibraryAvailable()) {
            assertTrue(vkProbe.nativeLibraryLoaded)
            if (vkProbe.status == VulkanProbeStatus.AVAILABLE) {
                assertFalse(vkProbe.deviceName.isNullOrBlank())
                assertTrue(vkProbe.memoryHeaps.isNotEmpty())
            }
        } else {
            assertEquals(VulkanProbeStatus.NATIVE_LIBRARY_MISSING, vkProbe.status)
        }

        // 6. Android Thermal API honesty
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null) {
                val rawStatus = runCatching { pm.currentThermalStatus }.getOrNull()
                if (rawStatus == null) {
                    assertEquals(ThermalSeverity.UNAVAILABLE, live.thermalSeverity)
                } else {
                    assertTrue(
                        "Thermal severity must be a real mapped level on API 29+",
                        live.thermalSeverity != ThermalSeverity.UNAVAILABLE
                    )
                }
            }
        } else {
            assertEquals(
                "Pre-API 29 must report UNAVAILABLE rather than assuming NOMINAL",
                ThermalSeverity.UNAVAILABLE,
                live.thermalSeverity
            )
        }

        Log.i(
            DeviceTestConfig.TAG,
            "Hardware profile: model=${profile.deviceModel}, sdk=${profile.androidSdkInt} (${profile.androidVersion}), " +
                "abi=${profile.primaryAbi}, cores=${profile.cpuClusters.onlineCores}/${profile.cpuClusters.totalCores}, " +
                "topology='${profile.cpuClusters.topologyLabel}', sysfsRestricted=${profile.cpuClusters.sysfsRestricted}, " +
                "readableFreqs=${coreFrequencies.size}, availRamMb=${live.availableRamMb}/${live.totalRamMb}, " +
                "procFootprintMb=${procMem.effectiveProcessFootprintMb}, thermal=${live.thermalSeverity.name}, " +
                "vulkan=${vkProbe.status}/${vkProbe.deviceName}"
        )

        // 7. Verify hardware & memory telemetry persisted to SQLite diagnostics
        harness.controller.flushPendingPersistence()
        val cpuEvents = harness.storage.queryEvents(
            DiagnosticEventQuery(module = DiagnosticSubsystem.CPU_MANAGER, limit = 50)
        )
        val probeEvent = cpuEvents.firstOrNull { it.eventType == "cpu_topology_probed" }
        assertTrue("Expected cpu_topology_probed persisted event", probeEvent != null)
        assertEquals("false", probeEvent!!.diagnosticDetails["affinity_control_supported"])
        assertEquals("false", probeEvent.diagnosticDetails["frequency_control_supported"])

        val thermalEvents = harness.storage.queryEvents(
            DiagnosticEventQuery(module = DiagnosticSubsystem.THERMAL_MANAGER, limit = 50)
        )
        assertTrue(thermalEvents.any { it.eventType == "thermal_monitoring_started" })

        val memMetrics = harness.storage.queryMetrics(
            DiagnosticMetricQuery(metricName = DiagnosticMetricId.MEMORY_USED_MB.metricName, limit = 50)
        )
        assertTrue("Expected MEMORY_USED_MB sample recorded", memMetrics.isNotEmpty())
    }
}
