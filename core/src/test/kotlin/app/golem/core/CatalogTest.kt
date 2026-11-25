package app.golem.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fixtures are real files of shot 55090 (discharge.json with long arrays trimmed). */
class CatalogTest {
    private fun fixture(name: String): String =
        javaClass.getResource("/fixtures/$name")!!.readText()

    private val manifest = DischargeManifest.parse(fixture("discharge-55090.json"))!!

    @Test fun manifestTopLevel() {
        assertEquals(55090, manifest.number)
        assertEquals("real", manifest.mode)
        assertEquals(4809, manifest.sessionNumber)
        assertEquals(2012, manifest.shiftNumber)
        assertEquals("completed", manifest.outcome)
        assertEquals("Repeat 55088, U_Bt set to 850V", manifest.comment)
        assertEquals("2026-11-25T15:44:12.420301Z", manifest.startedAt.toString())
        assertEquals("training_courses.universities.ctu_cz.prpl_en.energy_confinement_meas_2026", manifest.setupId)
        assertEquals(12, manifest.moduleIds.size)
    }

    @Test fun phasesAreInDischargeOrderWithStatus() {
        val tf = manifest.phases("infrastructure.toroidal_magnetic_field")
        assertEquals(listOf("preparing", "arming", "executing", "ready_for_trigger", "securing", "publishing"), tf.map { it.name })
        assertTrue(tf.all { it.status == ModuleStatus.OK })

        val cams = manifest.phases("diagnostics.fast_cameras")
        val publishing = cams.single { it.name == "publishing" }
        assertEquals(ModuleStatus.FAILED, publishing.status)
        assertTrue(publishing.errors.single().startsWith("videos: diagnostics.fast_cameras.pc fetch_videos failed"))

        val spectro = manifest.phases("diagnostics.mini_spectrometer")
        assertEquals(ModuleStatus.WARNING, spectro.single { it.name == "collecting" }.status) // not_armed
    }

    @Test fun singleErrorStringFails() {
        val p = manifest.phases("diagnostics.basic_diagnostics_training_courses").single { it.name == "publishing" }
        assertEquals(ModuleStatus.FAILED, p.status)
        assertTrue(p.errors.single().contains("rigol_mso5204_b acquisition_state failed"))
    }

    @Test fun quantitiesAndParameters() {
        val q = manifest.quantities("diagnostics.basic_diagnostics")
        val loop = q.single { it.name == "loop_voltage" }
        assertEquals("V", loop.unit)
        assertEquals("discharge", loop.section)
        assertTrue(loop.description!!.startsWith("Voltage induced"))
        assertEquals(listOf("gas" to "H2", "pressure_mpa" to "12.0"), manifest.parameters("infrastructure.working_gas"))
    }

    @Test fun moduleFilesFromEvidence() {
        assertEquals(mapOf("acquisition.csv" to null, "screenshot.png" to null), manifest.moduleFiles("diagnostics.basic_diagnostics"))
        assertEquals(10000407L, manifest.moduleFiles("diagnostics.interferometry")["ch1.isf"])
    }

    @Test fun catalogMergesConductorAndAnalysisTrees() {
        val folders = mapOf("Diagnostics" to Listing.parse(fixture("listing-diagnostics.html"))!!.map { it.name })
        assertEquals(listOf("BasicDiagnostics", "FastCameras", "Interferometry", "MiniSpectrometer", "PlasmaDetection"), folders["Diagnostics"])
        val modules = ModuleCatalog.build(55090, manifest, folders)

        val basic = modules.single { it.id == "diagnostics.basic_diagnostics" }
        assertEquals("Diagnostics", basic.category)
        assertEquals("Basic diagnostics", basic.name)
        assertEquals("55090/Diagnostics/BasicDiagnostics/", basic.analysisDir)
        assertEquals(ModuleStatus.OK, basic.status)
        assertEquals(
            listOf("Conductor report", "acquisition.csv", "screenshot.png"),
            basic.conductorFiles.map { it.name },
        )
        assertEquals(
            "https://golem.fjfi.cvut.cz/shotdir/55090/conductor/modules/diagnostics/basic_diagnostics/acquisition.csv",
            basic.conductorFiles[1].url,
        )

        assertEquals(ModuleStatus.FAILED, modules.single { it.id == "diagnostics.fast_cameras" }.status)

        // PlasmaDetection has no Conductor module: it becomes an analysis-only module.
        val pd = modules.single { it.id == "legacy:Diagnostics/PlasmaDetection" }
        assertEquals("Plasma detection", pd.name)
        assertEquals("55090/Diagnostics/PlasmaDetection/", pd.analysisDir)
        assertFalse(pd.isConductor)

        val gas = modules.single { it.id == "infrastructure.working_gas" }
        assertEquals("Infrastructure", gas.category)
        assertNull(gas.analysisDir)
        assertTrue(gas.roles.isNotEmpty())

        // Diagnostics first, then infrastructure.
        assertEquals("Diagnostics", modules.first().category)
        assertEquals("Infrastructure", modules.last().category)
    }

    @Test fun preConductorShotIsAnalysisOnly() {
        val modules = ModuleCatalog.build(54000, null, mapOf("Diagnostics" to listOf("BasicDiagnostics", "PetiProbe")))
        assertEquals(listOf("Basic diagnostics", "Peti probe"), modules.map { it.name })
        assertTrue(modules.none { it.isConductor })
    }

    @Test fun unknownModuleNeedsNoCode() {
        val json = """
            {"number": 60000, "modules_participating": ["diagnostics.new_thing"],
             "quantities": {"diagnostics.new_thing": {"discharge": {"flux": {"unit": "Wb", "description": "Flux"}}}},
             "evidence": {"modules": {"diagnostics.new_thing": {
                "arming": {"outcome": "armed", "observed_at": "2027-01-01T10:00:00+00:00"},
                "frobnicating": {"outcome": "done", "observed_at": "2027-01-01T10:00:05+00:00", "files": {"out.csv": 12}}}}}}
        """.trimIndent()
        val modules = ModuleCatalog.build(60000, DischargeManifest.parse(json)!!, mapOf("Diagnostics" to listOf("NewThing")))
        val m = modules.single()
        assertEquals("New thing", m.name)
        assertEquals(listOf("arming", "frobnicating"), m.phases.map { it.name })
        assertEquals("60000/Diagnostics/NewThing/", m.analysisDir)
        assertEquals("Wb", m.quantity("flux")!!.unit)
        assertEquals(FileKind.CSV, m.conductorFiles.single { it.name == "out.csv" }.kind)
    }

    @Test fun listingParsesApacheIndex() {
        val entries = Listing.parse(fixture("listing-basicdiagnostics-results.html"))!!
        val bt = entries.single { it.name == "Bt.csv" }
        assertEquals(FileKind.CSV, bt.kind)
        assertEquals(2L * 1024 * 1024, bt.sizeBytes)
        assertEquals("2026-11-25 16:48", bt.modified)
        assertEquals(FileKind.SCALAR, entries.single { it.name == "Bt_max" }.kind)
        assertTrue(entries.none { it.name.contains("Parent") || it.name.startsWith("?") })

        val root = Listing.parse(fixture("listing-root.html"))!!
        assertTrue(root.single { it.name == "Diagnostics" }.isDir)
        assertEquals(FileKind.HTML, root.single { it.name == "conductor.html" }.kind)

        assertNull(Listing.parse("<html><title>GOLEM</title></html>"))
    }

    @Test fun moduleContentsGroupsFiles() = runBlocking {
        val pages = mapOf(
            "55090/Diagnostics/BasicDiagnostics/" to fixture("listing-basicdiagnostics.html"),
            "55090/Diagnostics/BasicDiagnostics/Results/" to fixture("listing-basicdiagnostics-results.html"),
            "55090/Diagnostics/BasicDiagnostics/Results/Ip_max" to "1.63\n",
            "55090/Diagnostics/BasicDiagnostics/Results/Bt_max" to "0.21\n",
        )
        val api = GolemApi(fetch = { path, _ -> pages[path]?.let { Resp(it) } })
        val module = ModuleCatalog.build(55090, manifest, mapOf("Diagnostics" to listOf("BasicDiagnostics")))
            .single { it.id == "diagnostics.basic_diagnostics" }
        val c = api.moduleContents(module)
        assertEquals("1.63", c.results.single { it.name == "Ip_max" }.value)
        assertTrue(c.signals.any { it.path == "55090/Diagnostics/BasicDiagnostics/Results/Ip.csv" })
        assertEquals(listOf("jup-nb_stderr.log", "jup-nb_stdout.log"), c.logs.map { it.name })
        assertEquals(listOf("StandardDAS.ipynb"), c.notebooks.map { it.name })
        assertTrue(c.reports.any { it.name == "analysis.html" })
        assertTrue(c.images.any { it.name == "expsetup.svg" })
        assertNotNull(c.folders) // Results/ is folded in, not listed as a folder
        assertTrue(c.folders.none { it.name == "Results" })
    }

    @Test fun duplicateResultsAreShownOnce() {
        val dir = "1/Diagnostics/Interferometry/"
        val entries = listOf(DirEntry("ne_lav_max", false, null, 9), DirEntry("ne_lav_mean", false, null, 9), DirEntry("Results", true, null, null))
        val results = listOf(DirEntry("ne_lav_max", false, null, 9), DirEntry("ne_lav_mean", false, null, 9))
        val values = mapOf(
            dir + "ne_lav_max" to "5.78e18", dir + "Results/ne_lav_max" to "5.78e18",
            dir + "ne_lav_mean" to "1.6e18", dir + "Results/ne_lav_mean" to "1.7e18",
        )
        val c = ModuleContents.group(
            dir, entries + DirEntry("ne_lav.csv", false, null, 2600000), results + DirEntry("ne_lav.csv", false, null, 2600000), values, null,
        )
        assertEquals(listOf("ne_lav_max", "ne_lav_mean", "Results/ne_lav_mean"), c.results.map { it.name })
        assertEquals(listOf(dir + "Results/ne_lav.csv"), c.signals.map { it.path })
    }

    @Test fun errorRulesOnShot55090() = runBlocking {
        val files = mapOf(
            "55090/conductor/discharge.json" to fixture("discharge-55090.json"),
            "55090/Diagnostics/" to fixture("listing-diagnostics.html"),
            "55090/Diagnostics/FastCameras/jup-nb_stderr.log" to fixture("fastcameras-stderr.log"),
            "55090/Diagnostics/BasicDiagnostics/jup-nb_stderr.log" to "[NbConvertApp] Writing 1 bytes\n",
        )
        val api = GolemApi(fetch = { path, _ -> files[path]?.let { Resp(it) } })

        val failed = api.moduleErrors(55090, setOf(ErrorRule.PHASE_FAILED))
        assertEquals(
            setOf("diagnostics.fast_cameras", "diagnostics.basic_diagnostics_training_courses"),
            failed.map { it.moduleId }.toSet(),
        )
        assertTrue(failed.first { it.moduleId == "diagnostics.fast_cameras" }.detail.contains("fetch_videos failed"))

        val tb = api.moduleErrors(55090, setOf(ErrorRule.TRACEBACK))
        assertEquals(listOf("diagnostics.fast_cameras"), tb.map { it.moduleId })

        assertTrue(api.moduleErrors(55090, emptySet()).isEmpty())
    }

    @Test fun tracebackRule() {
        assertTrue(ErrorRules.hasTraceback(fixture("fastcameras-stderr.log")))
        assertFalse(ErrorRules.hasTraceback("[NbConvertApp] Converting notebook x.ipynb to html\n[NbConvertApp] Writing 1234 bytes"))
    }

    @Test fun humanize() {
        assertEquals("Basic diagnostics", ModuleCatalog.humanize("basic_diagnostics"))
        assertEquals("Plasma detection", ModuleCatalog.humanize("PlasmaDetection"))
        assertEquals("ECE radiometer", ModuleCatalog.humanize("ECE_radiometer"))
        assertEquals("Radiometer ECE", ModuleCatalog.humanize("RadiometerECE"))
        assertEquals("Basic diagnostics 4 train courses", ModuleCatalog.humanize("BasicDiagnostics4TrainCourses"))
    }

    @Test fun dimensionlessUnitsAreHidden() {
        assertNull(Quantity("hold_for_trigger", "parameters", null, null, "1").displayUnit)
        assertEquals("V", Quantity("voltage_v", "parameters", null, null, "V").displayUnit)
        assertNull(Quantity("x", "parameters", null, null, " ").displayUnit)
    }
}
