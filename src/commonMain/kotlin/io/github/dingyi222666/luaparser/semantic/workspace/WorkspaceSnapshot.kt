package io.github.dingyi222666.luaparser.semantic.workspace

import io.github.dingyi222666.luaparser.semantic.workspace.std.BuiltinOverlaySnapshot

data class WorkspaceSnapshot(
    val files: Map<VirtualPath, FileSnapshot> = emptyMap(),
    val metadata: Map<String, String> = emptyMap(),
    val extraProviders: Map<VirtualPath, FileSnapshot> = emptyMap(),
    val builtinOverlay: BuiltinOverlaySnapshot = BuiltinOverlaySnapshot.EMPTY,
    val graph: WorkspaceModuleGraph = WorkspaceModuleGraph.EMPTY
) {
    /**
     * Snapshot of a single workspace or builtin file.
     *
     * Preserves the full public `data class` surface (`copy`, `equals`, `hashCode`, `toString`,
     * `component1..7`, and primary constructor defaults) while allowing builtin overlay entries
     * constructed via [lazy] to defer parsing/binding for [documentFacts],
     * [legacyModuleEnvironment], and [semanticFile] until first access.
     */
    class FileSnapshot private constructor(
        val cacheKey: String?,
        private val documentFactsBacking: Any?,
        val factsSignature: String?,
        private val legacyModuleEnvironmentBacking: Any?,
        val moduleExportSurface: ModuleExportSurface?,
        val publicFingerprint: WorkspacePublicFingerprint?,
        private val semanticFileBacking: Any?
    ) {
        constructor(
            cacheKey: String? = null,
            documentFacts: DocumentFacts? = null,
            factsSignature: String? = null,
            legacyModuleEnvironment: LegacyModuleEnvironment? = null,
            moduleExportSurface: ModuleExportSurface? = null,
            publicFingerprint: WorkspacePublicFingerprint? = null,
            semanticFile: WorkspaceSemanticFile? = null
        ) : this(
            cacheKey = cacheKey,
            documentFactsBacking = documentFacts,
            factsSignature = factsSignature,
            legacyModuleEnvironmentBacking = legacyModuleEnvironment,
            moduleExportSurface = moduleExportSurface,
            publicFingerprint = publicFingerprint,
            semanticFileBacking = semanticFile
        )

        val documentFacts: DocumentFacts?
            get() = unwrapSlot(documentFactsBacking)

        val legacyModuleEnvironment: LegacyModuleEnvironment?
            get() = unwrapSlot(legacyModuleEnvironmentBacking)

        val semanticFile: WorkspaceSemanticFile?
            get() = unwrapSlot(semanticFileBacking)

        internal val isDocumentFactsMaterialized: Boolean
            get() = isSlotMaterialized(documentFactsBacking)

        internal val isLegacyModuleEnvironmentMaterialized: Boolean
            get() = isSlotMaterialized(legacyModuleEnvironmentBacking)

        internal val isSemanticFileMaterialized: Boolean
            get() = isSlotMaterialized(semanticFileBacking)

        internal fun withModuleExportSurface(moduleExportSurface: ModuleExportSurface?): FileSnapshot =
            FileSnapshot(
                cacheKey = cacheKey,
                documentFactsBacking = documentFactsBacking,
                factsSignature = factsSignature,
                legacyModuleEnvironmentBacking = legacyModuleEnvironmentBacking,
                moduleExportSurface = moduleExportSurface,
                publicFingerprint = publicFingerprint,
                semanticFileBacking = semanticFileBacking
            )

        operator fun component1(): String? = cacheKey
        operator fun component2(): DocumentFacts? = documentFacts
        operator fun component3(): String? = factsSignature
        operator fun component4(): LegacyModuleEnvironment? = legacyModuleEnvironment
        operator fun component5(): ModuleExportSurface? = moduleExportSurface
        operator fun component6(): WorkspacePublicFingerprint? = publicFingerprint
        operator fun component7(): WorkspaceSemanticFile? = semanticFile

        fun copy(
            cacheKey: String? = this.cacheKey,
            documentFacts: DocumentFacts? = this.documentFacts,
            factsSignature: String? = this.factsSignature,
            legacyModuleEnvironment: LegacyModuleEnvironment? = this.legacyModuleEnvironment,
            moduleExportSurface: ModuleExportSurface? = this.moduleExportSurface,
            publicFingerprint: WorkspacePublicFingerprint? = this.publicFingerprint,
            semanticFile: WorkspaceSemanticFile? = this.semanticFile
        ): FileSnapshot = FileSnapshot(
            cacheKey = cacheKey,
            documentFacts = documentFacts,
            factsSignature = factsSignature,
            legacyModuleEnvironment = legacyModuleEnvironment,
            moduleExportSurface = moduleExportSurface,
            publicFingerprint = publicFingerprint,
            semanticFile = semanticFile
        )

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is FileSnapshot) return false
            // Compare eager fields first so mismatched snapshots never force lazy slots.
            return cacheKey == other.cacheKey &&
                factsSignature == other.factsSignature &&
                moduleExportSurface == other.moduleExportSurface &&
                publicFingerprint == other.publicFingerprint &&
                documentFacts == other.documentFacts &&
                legacyModuleEnvironment == other.legacyModuleEnvironment &&
                semanticFile == other.semanticFile
        }

        override fun hashCode(): Int {
            var result = cacheKey?.hashCode() ?: 0
            result = 31 * result + (documentFacts?.hashCode() ?: 0)
            result = 31 * result + (factsSignature?.hashCode() ?: 0)
            result = 31 * result + (legacyModuleEnvironment?.hashCode() ?: 0)
            result = 31 * result + (moduleExportSurface?.hashCode() ?: 0)
            result = 31 * result + (publicFingerprint?.hashCode() ?: 0)
            result = 31 * result + (semanticFile?.hashCode() ?: 0)
            return result
        }

        override fun toString(): String =
            "FileSnapshot(cacheKey=$cacheKey, documentFacts=$documentFacts, factsSignature=$factsSignature, " +
                "legacyModuleEnvironment=$legacyModuleEnvironment, moduleExportSurface=$moduleExportSurface, " +
                "publicFingerprint=$publicFingerprint, semanticFile=$semanticFile)"

        private class LazySlot<out T>(val delegate: Lazy<T>)

        @Suppress("UNCHECKED_CAST")
        private fun <T> unwrapSlot(backing: Any?): T? = when (backing) {
            is LazySlot<*> -> backing.delegate.value as T?
            else -> backing as T?
        }

        private fun isSlotMaterialized(backing: Any?): Boolean = when (backing) {
            is LazySlot<*> -> backing.delegate.isInitialized()
            else -> true
        }

        companion object {
            internal fun lazy(
                cacheKey: String? = null,
                factsSignature: String? = null,
                moduleExportSurface: ModuleExportSurface? = null,
                publicFingerprint: WorkspacePublicFingerprint? = null,
                documentFacts: Lazy<DocumentFacts?>,
                legacyModuleEnvironment: Lazy<LegacyModuleEnvironment?>,
                semanticFile: Lazy<WorkspaceSemanticFile?>
            ): FileSnapshot = FileSnapshot(
                cacheKey = cacheKey,
                documentFactsBacking = LazySlot(documentFacts),
                factsSignature = factsSignature,
                legacyModuleEnvironmentBacking = LazySlot(legacyModuleEnvironment),
                moduleExportSurface = moduleExportSurface,
                publicFingerprint = publicFingerprint,
                semanticFileBacking = LazySlot(semanticFile)
            )
        }
    }
}
