package io.github.dingyi222666.luaparser.semantic.workspace

import io.github.dingyi222666.luaparser.semantic.types.model.*

data class WorkspacePublicFingerprint(
    val providedModuleNames: Set<String>,
    val value: String,
    /**
     * Fingerprint of this document's provider-global symbol surface (see
     * [globalSymbolsFingerprint]). Empty until semantic analysis attached it; consumers read
     * provider globals through the module resolver, so a change here is a public-surface
     * change even when the module export surface ([value]) is untouched.
     */
    val globalSymbolsFingerprint: String = "",
    /** Includes environment extensions (table.foo) as well as introduced globals. */
    val globalWriteNames: Set<String> = emptySet()
) {
    /**
     * Free (non-locally-bound) identifier read roots captured during [DocumentFactsCollector].
     * Kept as a body property so data-class equality/hashCode/copy/serialization remain 100%
     * unchanged while [WorkspaceDirtySetPlanner] avoids false global-dependency edges caused
     * by local variables or parameters that happen to share a name with a global in another file.
     */
    internal var freeReferencedNames: Set<String>? = null

    /**
     * Names of chunk-level AST global declarations (`DeclarationKind.GLOBAL && DeclarationOrigin.AST`)
     * introduced by this document. Matches [WorkspaceModuleResolver.sharedGlobalSymbol], which only
     * shares introduced globals (never `extendsExistingGlobal` mutations like `table.foo = ...` or
     * `activity.actionBar.elevation = 1`) across files without an explicit require/import edge.
     */
    internal var introducedGlobalNames: Set<String>? = null

    companion object {
        fun from(
            documentFacts: DocumentFacts?,
            moduleExportSurface: ModuleExportSurface?,
            publicTypeAnnotations: String = ""
        ): WorkspacePublicFingerprint {
            val providedModuleNames = providedModuleNamesForFacts(documentFacts)
                .sorted()
                .toCollection(linkedSetOf())
            val payload = StringBuilder(128).apply {
                append("providers=")
                var first = true
                for (name in providedModuleNames) {
                    if (!first) append('|') else first = false
                    append(name)
                }
                append('\n')
                append("surface=")
                if (moduleExportSurface != null) {
                    appendSurface(moduleExportSurface, linkedSetOf())
                }
                append('\n')
                append("typeAnnotations=")
                append(publicTypeAnnotations)
            }
            return WorkspacePublicFingerprint(
                providedModuleNames = providedModuleNames,
                value = workspaceFingerprintHash(payload)
            )
        }

        private fun StringBuilder.appendSurface(
            surface: ModuleExportSurface,
            javaClassStack: MutableSet<String>
        ) {
            append(surface.sourceForm.name)
            append('#')
            append(surface.hasSeeAllFallback)
            append('#')
            surface.moduleEnvironmentMode?.let { append(it.name) }
            append('#')
            appendModuleType(surface.moduleType, javaClassStack)
        }

        /** Shared `fields=…;methods=…;index=…` payload segment (module and table serialization). */
        private fun StringBuilder.appendFieldMethodIndex(
            fields: Map<String, Type>,
            methods: Map<String, Type>,
            keyType: Type?,
            valueType: Type?,
            javaClassStack: MutableSet<String>
        ) {
            append("fields=")
            appendTypeMap(fields, javaClassStack)
            append(";methods=")
            appendTypeMap(methods, javaClassStack)
            append(";index=")
            if (keyType != null && valueType != null) {
                appendType(keyType, javaClassStack)
                append("->")
                appendType(valueType, javaClassStack)
            }
        }

        private fun StringBuilder.appendTypeMap(
            entries: Map<String, Type>,
            javaClassStack: MutableSet<String>
        ) {
            if (entries.isEmpty()) return
            val sorted = if (entries.size == 1) entries.entries.toList() else sortedEntries(entries)
            for (i in sorted.indices) {
                if (i > 0) append('|')
                val entry = sorted[i]
                append(entry.key)
                append(':')
                appendType(entry.value, javaClassStack)
            }
        }

        private fun StringBuilder.appendModuleType(
            moduleType: ModuleType,
            javaClassStack: MutableSet<String>
        ) {
            append("name=")
            append(moduleType.moduleName)
            append(';')
            val idx = moduleType.indexSignature
            appendFieldMethodIndex(moduleType.fields, moduleType.methods, idx?.keyType, idx?.valueType, javaClassStack)
        }

        /** Shared `a|b|c` child-type serialization (overloads, unions, type arguments...). */
        private fun StringBuilder.appendTypes(
            types: List<Type>,
            javaClassStack: MutableSet<String>
        ) {
            for (i in types.indices) {
                if (i > 0) append('|')
                appendType(types[i], javaClassStack)
            }
        }

        private fun StringBuilder.appendType(
            type: Type,
            javaClassStack: MutableSet<String>
        ) {
            when (type) {
                is ModuleType -> {
                    append("module(")
                    appendModuleType(type, javaClassStack)
                    append(')')
                }
                is TableType -> {
                    append("table(")
                    val idx = type.indexSignature
                    appendFieldMethodIndex(type.fields, type.methods, idx?.keyType, idx?.valueType, javaClassStack)
                    append(')')
                }
                is LiteralType -> {
                    append("literal(")
                    append(type.baseType.name)
                    append(':')
                    append(type.value)
                    append(')')
                }
                is FunctionType -> {
                    append("fun(typeParameters=")
                    appendTypes(type.typeParameters, javaClassStack)
                    append(";parameters=")
                    val params = type.parameters
                    for (i in params.indices) {
                        if (i > 0) append('|')
                        val parameter = params[i]
                        append(parameter.name)
                        append(':')
                        appendType(parameter.type, javaClassStack)
                        append(':')
                        append(parameter.optional)
                        append(':')
                        append(parameter.vararg)
                    }
                    append(")->")
                    appendType(type.returnType, javaClassStack)
                }
                is OverloadedFunctionType -> {
                    append("overload(")
                    appendTypes(type.callSignatures, javaClassStack)
                    append(')')
                }
                is JavaClassType -> appendJavaClassType(type, javaClassStack)
                is JavaInstanceType -> {
                    append("javaInstance(name=")
                    appendJavaTypeName(type.javaName)
                    append(";class=")
                    appendJavaClassType(type.classType, javaClassStack)
                    append(";typeArguments=")
                    appendTypes(type.typeArguments, javaClassStack)
                    append(')')
                }
                is JavaConstructorType -> {
                    append("javaConstructor(owner=")
                    appendJavaTypeName(type.owner)
                    append(";visibility=")
                    append(type.visibility.name)
                    append(";signature=")
                    appendType(type.signature, javaClassStack)
                    append(')')
                }
                is JavaMemberType -> {
                    append(if (type is JavaStaticMemberType) "javaStaticMember" else "javaInstanceMember")
                    append("(owner=")
                    appendJavaTypeName(type.owner)
                    append(";name=")
                    append(type.memberName)
                    append(";kind=")
                    append(type.memberKind.name)
                    append(";visibility=")
                    append(type.visibility.name)
                    append(";type=")
                    appendType(type.valueType, javaClassStack)
                    append(')')
                }
                is JavaOverloadType -> {
                    append("javaOverload(name=")
                    appendJavaTypeName(type.javaName)
                    append(";overloadName=")
                    append(type.overloadName)
                    append(";signatures=")
                    appendTypes(type.callSignatures, javaClassStack)
                    append(')')
                }
                is JavaPrimitiveType -> {
                    append("javaPrimitive(")
                    append(type.kind.name)
                    append(':')
                    append(type.name)
                    append(')')
                }
                is JavaArrayType -> {
                    append("javaArray(")
                    append(type.dimensions)
                    append(':')
                    appendType(type.elementType, javaClassStack)
                    append(')')
                }
                is CallableType -> {
                    append("callable(")
                    appendTypes(type.callSignatures, javaClassStack)
                    append(')')
                }
                is UnionType -> {
                    append("union(")
                    val parts = type.types.map { buildString { appendType(it, javaClassStack) } }.sorted()
                    for (i in parts.indices) {
                        if (i > 0) append('|')
                        append(parts[i])
                    }
                    append(')')
                }
                is IntersectionType -> {
                    append("intersection(")
                    val parts = type.types.map { buildString { appendType(it, javaClassStack) } }.sorted()
                    for (i in parts.indices) {
                        if (i > 0) append('|')
                        append(parts[i])
                    }
                    append(')')
                }
                is TupleType -> {
                    append("tuple(")
                    appendTypes(type.elementTypes, javaClassStack)
                    append(')')
                }
                is MultiReturnType -> {
                    append("multi(")
                    appendTypes(type.types, javaClassStack)
                    append(')')
                }
                is VarargType -> {
                    append("vararg(")
                    appendType(type.elementType, javaClassStack)
                    append(')')
                }
                is ArrayType -> {
                    append("array(")
                    appendType(type.elementType, javaClassStack)
                    append(')')
                }
                is ClassType -> {
                    append("class(")
                    append(type.name)
                    append(";superClass=")
                    type.superClass?.let { appendType(it, javaClassStack) }
                    append(";superType=")
                    type.superType?.let { appendType(it, javaClassStack) }
                    append(";typeParameters=")
                    appendTypes(type.typeParameters, javaClassStack)
                    append(";alias=")
                    type.alias?.let { appendType(it, javaClassStack) }
                    append(";javaClass=")
                    type.javaClassName?.let { append(it) }
                    append(";fields=")
                    appendTypeMap(type.fields, javaClassStack)
                    append(";methods=")
                    appendTypeMap(type.methods, javaClassStack)
                    append(')')
                }
                is AliasType -> {
                    append("alias(")
                    append(type.name)
                    append(':')
                    appendType(type.target, javaClassStack)
                    append(')')
                }
                is TypeParameterType -> {
                    append("typeparam(")
                    append(type.name)
                    append(':')
                    type.constraint?.let { appendType(it, javaClassStack) }
                    append(':')
                    type.defaultType?.let { appendType(it, javaClassStack) }
                    append(')')
                }
                is AppliedType -> {
                    append("applied(")
                    append(type.baseName)
                    append(':')
                    appendTypes(type.typeArguments, javaClassStack)
                    append(')')
                }
                is PrimitiveType -> {
                    append("primitive(")
                    append(type.kind.name)
                    append(':')
                    append(type.name)
                    append(')')
                }
                is CustomType -> {
                    append("custom(")
                    append(type.name)
                    append(')')
                }
                UnknownType -> append("unknown")
                ErrorType -> append("error")
                NeverType -> append("never")
            }
        }

        private fun StringBuilder.appendJavaClassType(
            type: JavaClassType,
            javaClassStack: MutableSet<String>
        ) {
            val stackKey = type.javaName.binaryName
            if (!javaClassStack.add(stackKey)) {
                append("javaClassRef(")
                appendJavaTypeName(type.javaName)
                append(')')
                return
            }

            try {
                append("javaClass(name=")
                appendJavaTypeName(type.javaName)
                append(";constructors=")
                appendTypes(type.constructors.overloads, javaClassStack)
                append(";staticMembers=")
                appendTypeMap(type.staticMembers, javaClassStack)
                append(";instanceMembers=")
                appendTypeMap(type.instanceMembers, javaClassStack)
                append(";innerClasses=")
                val innerEntries = type.innerClasses
                if (innerEntries.isNotEmpty()) {
                    val sortedInner = if (innerEntries.size == 1) innerEntries.entries.toList() else sortedEntries(innerEntries)
                    for (i in sortedInner.indices) {
                        if (i > 0) append('|')
                        val entry = sortedInner[i]
                        append(entry.key)
                        append(':')
                        appendJavaClassType(entry.value, javaClassStack)
                    }
                }
                append(";superClass=")
                type.superClass?.let { appendJavaClassType(it, javaClassStack) }
                append(";interfaces=")
                if (type.interfaces.isNotEmpty()) {
                    val ifaceParts = type.interfaces.map {
                        buildString { appendJavaClassType(it, javaClassStack) }
                    }.sorted()
                    for (i in ifaceParts.indices) {
                        if (i > 0) append('|')
                        append(ifaceParts[i])
                    }
                }
                append(";typeParameters=")
                appendTypes(type.typeParameters, javaClassStack)
                append(')')
            } finally {
                javaClassStack.remove(stackKey)
            }
        }

        private fun StringBuilder.appendJavaTypeName(name: JavaTypeName) {
            append(name.binaryName)
            append(':')
            append(name.canonicalName)
        }
    }
}

private fun <T> sortedEntries(map: Map<String, T>): List<Map.Entry<String, T>> =
    map.entries.sortedBy { it.key }

internal fun providedModuleNamesForFacts(documentFacts: DocumentFacts?): Set<String> {
    if (documentFacts == null) {
        return emptySet()
    }

    val result = linkedSetOf<String>()
    for (call in documentFacts.legacyModuleCalls) {
        if (call.isTopLevel) result.add(call.moduleName)
    }
    for (candidate in documentFacts.moduleNameCandidates) {
        if (candidate.source == DocumentFacts.ModuleNameCandidateSource.VIRTUAL_PATH) {
            result.add(candidate.moduleName)
        }
    }
    return result
}

internal fun workspaceFingerprintHash(text: CharSequence): String {
    var hash = -3750763034362895579L
    val prime = 1099511628211L
    for (i in 0 until text.length) {
        hash = hash xor text[i].code.toLong()
        hash *= prime
    }
    return hash.toULong().toString(16).padStart(16, '0')
}

internal fun workspaceFingerprintHash(text: String): String =
    workspaceFingerprintHash(text as CharSequence)

/** Complete global writes, including repeated assignments and full nested values/bodies. */
internal fun globalSymbolsFingerprint(
    writes: List<io.github.dingyi222666.luaparser.parser.ast.node.BaseASTNode>,
    source: SourceTokenFingerprint
): String {
    val sb = StringBuilder(writes.size * 18)
    for (write in writes) {
        sb.append(source.hash(write.range)).append(';')
    }
    return workspaceFingerprintHash(sb)
}
