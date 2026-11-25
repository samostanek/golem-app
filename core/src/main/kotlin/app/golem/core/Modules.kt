package app.golem.core

/** A file on the shot server; [path] is relative to `shotdir/`. */
data class RemoteFile(val name: String, val path: String, val sizeBytes: Long?, val kind: FileKind) {
    val url: String get() = GolemApi.BASE + path
}

/**
 * Everything known about one module of one shot, before its folders are listed.
 *
 * A module can come from Conductor's record (id like `diagnostics.interferometry`), from the
 * legacy analysis tree (`Diagnostics/<CamelCase>/`), or both. Unknown modules need no code:
 * everything shown is derived from these generic sources.
 */
data class ModuleInfo(
    /** Conductor id, or `legacy:<Folder>/<Name>` for analysis-only folders. */
    val id: String,
    val category: String,
    val name: String,
    val participating: Boolean,
    val variant: String?,
    val status: ModuleStatus,
    val phases: List<Phase>,
    val parameters: List<Pair<String, String>>,
    val quantities: List<Quantity>,
    val roles: List<Role>,
    /** Conductor's report page and saved captures (`conductor/modules/<category>/<name>/`). */
    val conductorFiles: List<RemoteFile>,
    /** The analysis folder, e.g. `55090/Diagnostics/FastCameras/`, if there is one. */
    val analysisDir: String?,
) {
    val isConductor: Boolean get() = !id.startsWith(LEGACY_PREFIX)
    val errors: List<String> get() = phases.flatMap { p -> p.errors.map { "${p.name}: $it" } }

    fun quantity(name: String): Quantity? = quantities.firstOrNull { it.name == name }

    companion object {
        const val LEGACY_PREFIX = "legacy:"
    }
}

object ModuleCatalog {
    /** Category folders of the legacy tree that hold one folder per module. */
    val ANALYSIS_ROOTS = listOf("Diagnostics", "Analysis")

    /**
     * Conductor module name → analysis folder name, where snake_case → CamelCase doesn't match.
     * Add entries here when Conductor and the analysis tree disagree.
     */
    val FOLDER_OVERRIDES: Map<String, String> = mapOf(
        "basic_diagnostics_training_courses" to "BasicDiagnostics4TrainCourses",
    )

    /**
     * Builds the module list of shot [shot] from its Conductor record (null for pre-Conductor
     * shots or if the record is missing) and the folder names found under each analysis root
     * (e.g. "Diagnostics" → ["BasicDiagnostics", "PlasmaDetection", …]).
     */
    fun build(shot: Int, manifest: DischargeManifest?, analysisFolders: Map<String, List<String>>): List<ModuleInfo> {
        val unclaimed = analysisFolders.mapValues { it.value.toMutableList() }
        val out = mutableListOf<ModuleInfo>()

        manifest?.let { m ->
            val participating = m.participating
            for (id in m.moduleIds) {
                val category = id.substringBefore('.', "other")
                val name = id.substringAfter('.')
                val phases = m.phases(id)
                val folder = FOLDER_OVERRIDES[name] ?: camel(name)
                val analysisDir = unclaimed.entries.firstNotNullOfOrNull { (root, names) ->
                    names.firstOrNull { it.equals(folder, ignoreCase = true) }?.let { found ->
                        names.remove(found)
                        "$shot/$root/$found/"
                    }
                }
                val base = "$shot/conductor/modules/$category/$name/"
                val files = listOf(RemoteFile("Conductor report", base + "index.html", null, FileKind.HTML)) +
                    m.moduleFiles(id).map { (file, size) -> RemoteFile(file, base + file, size, FileKind.of(file, size)) }
                out += ModuleInfo(
                    id = id,
                    category = title(category),
                    name = humanize(name),
                    participating = id in participating || participating.isEmpty(),
                    variant = m.variant(id),
                    status = phases.fold(ModuleStatus.UNKNOWN) { acc, p -> worst(acc, p.status) },
                    phases = phases,
                    parameters = m.parameters(id),
                    quantities = m.quantities(id),
                    roles = m.roles(id),
                    conductorFiles = files,
                    analysisDir = analysisDir,
                )
            }
        }

        // Analysis folders no Conductor module claimed (e.g. PlasmaDetection, or every module of
        // a pre-Conductor shot) become analysis-only modules.
        for ((root, names) in unclaimed) for (folder in names) {
            out += ModuleInfo(
                id = "${ModuleInfo.LEGACY_PREFIX}$root/$folder",
                category = root,
                name = humanize(folder),
                participating = true,
                variant = null,
                status = ModuleStatus.UNKNOWN,
                phases = emptyList(),
                parameters = emptyList(),
                quantities = emptyList(),
                roles = emptyList(),
                conductorFiles = emptyList(),
                analysisDir = "$shot/$root/$folder/",
            )
        }
        return out.sortedWith(compareBy({ CATEGORY_ORDER.indexOf(it.category).let { i -> if (i < 0) 99 else i } }, { it.category }, { it.name }))
    }

    private val CATEGORY_ORDER = listOf("Diagnostics", "Analysis", "Infrastructure", "Facility")

    /** "basic_diagnostics" → "BasicDiagnostics". */
    fun camel(snake: String): String = snake.split('_').joinToString("") { it.replaceFirstChar(Char::uppercaseChar) }

    /** "basic_diagnostics" → "Basic diagnostics"; "PlasmaDetection" → "Plasma detection"; keeps acronyms. */
    fun humanize(id: String): String {
        val words = if ('_' in id || id.all { !it.isUpperCase() }) {
            id.split('_', '-').filter { it.isNotEmpty() }
        } else {
            Regex("[A-Z]+(?![a-z])|[A-Z]?[a-z]+|\\d+").findAll(id).map { it.value }.toList()
        }
        return words.mapIndexed { i, w ->
            when {
                w.length > 1 && w.all { it.isUpperCase() || it.isDigit() } -> w
                i == 0 -> w.lowercase().replaceFirstChar(Char::uppercaseChar)
                else -> w.lowercase()
            }
        }.joinToString(" ")
    }

    fun title(s: String): String = s.replaceFirstChar(Char::uppercaseChar)
}

/** A single value from a module folder, e.g. Results/Ip_max = 1.63. */
data class ResultValue(val name: String, val value: String, val file: RemoteFile, val quantity: Quantity?)

/** What a module's analysis folder holds, grouped for display. */
data class ModuleContents(
    val results: List<ResultValue>,
    val signals: List<RemoteFile>,
    val logs: List<RemoteFile>,
    val notebooks: List<RemoteFile>,
    val reports: List<RemoteFile>,
    val images: List<RemoteFile>,
    val other: List<RemoteFile>,
    val folders: List<RemoteFile>,
) {
    companion object {
        val EMPTY = ModuleContents(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

        /**
         * Groups the entries of a module folder ([dir]) and its `Results/` subfolder.
         * [values] holds the text of SCALAR files, by path.
         */
        fun group(
            dir: String,
            entries: List<DirEntry>,
            results: List<DirEntry>,
            values: Map<String, String>,
            module: ModuleInfo?,
        ): ModuleContents {
            fun file(base: String, e: DirEntry) = RemoteFile(e.name, base + e.name + if (e.isDir) "/" else "", e.sizeBytes, e.kind)
            val listed = entries.filter { !(it.isDir && it.name == "Results") }.map { file(dir, it) } +
                results.map { file(dir + "Results/", it) }
            // The same file published in the folder and in Results/ (same name and size) is listed once.
            val all = listed.groupBy { if (it.kind == FileKind.SCALAR) it.path else it.name + "/" + it.sizeBytes }
                .values.map { same -> same.firstOrNull { "/Results/" in it.path } ?: same.first() }
            val scalars = all.filter { it.kind == FileKind.SCALAR }
            val read = scalars.mapNotNull { f ->
                values[f.path]?.trim()?.takeIf { it.isNotEmpty() }?.let { ResultValue(f.name, it, f, module?.quantity(f.name)) }
            }
            // Some modules publish the same value both next to the notebook and in Results/:
            // show it once; if the copies disagree, show both, labelled by folder.
            val results = read.groupBy { it.name }.flatMap { (_, same) ->
                when {
                    same.size == 1 -> same
                    same.map { it.value }.distinct().size == 1 -> listOf(same.firstOrNull { "/Results/" in it.file.path } ?: same.first())
                    else -> same.map { r -> if ("/Results/" in r.file.path) r.copy(name = "Results/" + r.name) else r }
                }
            }
            return ModuleContents(
                results = results,
                signals = all.filter { it.kind == FileKind.CSV },
                logs = all.filter { it.kind == FileKind.LOG },
                notebooks = all.filter { it.kind == FileKind.NOTEBOOK },
                reports = all.filter { it.kind == FileKind.HTML || it.kind == FileKind.PDF },
                images = all.filter { it.kind == FileKind.IMAGE },
                other = all.filter {
                    it.kind !in setOf(
                        FileKind.SCALAR, FileKind.CSV, FileKind.LOG, FileKind.NOTEBOOK, FileKind.HTML, FileKind.PDF, FileKind.IMAGE, FileKind.DIRECTORY,
                    ) || (it.kind == FileKind.SCALAR && values[it.path].isNullOrBlank())
                },
                folders = all.filter { it.kind == FileKind.DIRECTORY },
            )
        }
    }
}

/** What counts as a module error, for notifications and badges. Chosen in the app's settings. */
enum class ErrorRule(val title: String, val description: String) {
    PHASE_FAILED("Conductor step failed", "A step in discharge.json failed or recorded an error."),
    TRACEBACK("Analysis traceback", "The module's jup-nb_stderr.log contains a Python traceback."),
    MISSING_OUTPUT("No analysis output", "The analysis folder has no results or signals (can be noisy)."),
}

/** One module that broke a rule. */
data class ModuleError(val moduleId: String, val moduleName: String, val rule: ErrorRule, val detail: String)

/** Rules that turn module output into errors, beyond Conductor's own step outcomes. */
object ErrorRules {
    /**
     * Applies [rules] to [modules]. [stderr] holds each module's jup-nb_stderr.log (by module id,
     * null if absent) and [contents] its listed analysis folder; both are only needed for the
     * rules that use them.
     */
    fun check(
        modules: List<ModuleInfo>,
        rules: Set<ErrorRule>,
        stderr: Map<String, String?> = emptyMap(),
        contents: Map<String, ModuleContents> = emptyMap(),
    ): List<ModuleError> = modules.flatMap { m ->
        buildList {
            if (ErrorRule.PHASE_FAILED in rules && m.status == ModuleStatus.FAILED) {
                add(ModuleError(m.id, m.name, ErrorRule.PHASE_FAILED, m.errors.firstOrNull() ?: "failed"))
            }
            if (ErrorRule.TRACEBACK in rules && stderr[m.id]?.let(::hasTraceback) == true) {
                add(ModuleError(m.id, m.name, ErrorRule.TRACEBACK, "Python traceback in jup-nb_stderr.log"))
            }
            val c = contents[m.id]
            if (ErrorRule.MISSING_OUTPUT in rules && m.analysisDir != null && c != null && c.results.isEmpty() && c.signals.isEmpty()) {
                add(ModuleError(m.id, m.name, ErrorRule.MISSING_OUTPUT, "no results or signals published"))
            }
        }
    }

    private val EXCEPTION_LINE = Regex("(?m)^\\w*(Error|Exception)(:|$)")

    /** True if an analysis log (e.g. jup-nb_stderr.log) contains a Python traceback. */
    fun hasTraceback(log: String): Boolean {
        val text = stripAnsi(log)
        return "Traceback (most recent call last)" in text || EXCEPTION_LINE.containsMatchIn(text)
    }
}
