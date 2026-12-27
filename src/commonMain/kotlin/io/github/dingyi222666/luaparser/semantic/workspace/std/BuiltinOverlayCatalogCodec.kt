package io.github.dingyi222666.luaparser.semantic.workspace.std

import io.github.dingyi222666.luaparser.parser.LuaVersion
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.Range
import io.github.dingyi222666.luaparser.semantic.api.SymbolKind
import io.github.dingyi222666.luaparser.semantic.types.model.*
import io.github.dingyi222666.luaparser.semantic.workspace.ModuleEnvironmentMode
import io.github.dingyi222666.luaparser.semantic.workspace.ModuleExportSurface
import io.github.dingyi222666.luaparser.semantic.workspace.VirtualPath
import io.github.dingyi222666.luaparser.semantic.workspace.WorkspacePublicFingerprint

/**
 * Pure-Kotlin deterministic binary + Base64 codec for precompiled core builtin overlays
 * ([LuaVersion.LUA_5_3], [LuaVersion.LUA_5_4], [LuaVersion.ANDROLUA_5_3]).
 *
 * Uses a shared string table and bottom-up interned [Type] table across all versions so
 * the serialized artifact stays compact and cold-decodes in a few milliseconds without
 * parsing any Lua source files.
 */
internal object BuiltinOverlayCatalogCodec {
    private val MAGIC = byteArrayOf('L'.code.toByte(), 'B'.code.toByte(), 'O'.code.toByte(), 'C'.code.toByte())
    private const val FORMAT_VERSION = 1

    // Type tags
    private const val TAG_UNKNOWN = 0
    private const val TAG_ERROR = 1
    private const val TAG_NEVER = 2
    private const val TAG_PRIMITIVE = 3
    private const val TAG_LITERAL = 4
    private const val TAG_CUSTOM = 5
    private const val TAG_ALIAS = 6
    private const val TAG_TYPE_PARAMETER = 7
    private const val TAG_APPLIED = 8
    private const val TAG_ARRAY = 9
    private const val TAG_VARARG = 10
    private const val TAG_TUPLE = 11
    private const val TAG_MULTI_RETURN = 12
    private const val TAG_UNION = 13
    private const val TAG_INTERSECTION = 14
    private const val TAG_FUNCTION = 15
    private const val TAG_OVERLOADED_FUNCTION = 16
    private const val TAG_TABLE = 17
    private const val TAG_MODULE = 18
    private const val TAG_CLASS = 19
    private const val TAG_JAVA_PRIMITIVE = 20
    private const val TAG_JAVA_ARRAY = 21
    private const val TAG_JAVA_CLASS = 22
    private const val TAG_JAVA_INSTANCE = 23
    private const val TAG_JAVA_CONSTRUCTOR = 24
    private const val TAG_JAVA_STATIC_MEMBER = 25
    private const val TAG_JAVA_INSTANCE_MEMBER = 26
    private const val TAG_JAVA_OVERLOAD = 27

    // Literal value tags
    private const val LIT_NULL = 0
    private const val LIT_STRING = 1
    private const val LIT_BOOLEAN = 2
    private const val LIT_INT = 3
    private const val LIT_LONG = 4
    private const val LIT_DOUBLE = 5
    private const val LIT_FLOAT = 6

    internal data class PrecompiledFileData(
        val cacheKey: String?,
        val factsSignature: String?,
        val moduleExportSurface: ModuleExportSurface?,
        val publicFingerprint: WorkspacePublicFingerprint?
    )

    internal data class PrecompiledProviderModule(
        val path: VirtualPath,
        val moduleName: String,
        val file: PrecompiledFileData
    )

    internal data class PrecompiledGlobals(
        val path: VirtualPath,
        val file: PrecompiledFileData,
        val globalNames: Set<String>,
        val moduleFieldNames: Map<String, Set<String>>,
        val metadataFingerprint: String
    )

    internal data class PrecompiledOverlay(
        val version: LuaVersion,
        val providerModules: List<PrecompiledProviderModule>,
        val globals: PrecompiledGlobals
    )

    /**
     * Decoded shared tables + per-version payload slices so individual [LuaVersion] overlays
     * can be materialized on demand without decoding unused versions.
     */
    internal class DecodedCatalog(
        private val bytes: ByteArray,
        private val strings: Array<String>,
        private val types: Array<Type>,
        private val versionSlices: Map<LuaVersion, IntRange>
    ) {
        private val decodedOverlays = LuaVersion.entries.associateWith { version ->
            lazy {
                val slice = versionSlices[version] ?: return@lazy null
                val reader = ByteReader(bytes, slice.first, slice.last + 1)
                readOverlay(version, reader, strings, types)
            }
        }

        fun overlayFor(version: LuaVersion): PrecompiledOverlay? =
            decodedOverlays[version]?.value
    }

    fun encode(overlays: List<BuiltinOverlaySnapshot>): String {
        val sorted = overlays.sortedBy { it.version.ordinal }
        val encoder = CatalogEncoder()
        val versionPayloads = sorted.map { overlay ->
            overlay.version to encoder.encodeOverlayPayload(overlay)
        }

        val out = ByteWriter(32768)
        out.writeBytes(MAGIC)
        out.writeVarInt(FORMAT_VERSION)

        // String pool
        out.writeVarInt(encoder.strings.size)
        encoder.strings.forEach { str ->
            val utf8 = str.encodeToByteArray()
            out.writeVarInt(utf8.size)
            out.writeBytes(utf8)
        }

        // Interned Type pool (post-order: every referenced child ID < current ID)
        out.writeVarInt(encoder.encodedTypes.size)
        encoder.encodedTypes.forEach { encodedType ->
            out.writeBytes(encodedType)
        }

        // Per-version slices with byte-length prefixes for O(1) skipping on decode
        out.writeVarInt(versionPayloads.size)
        versionPayloads.forEach { (version, payload) ->
            out.writeByte(version.ordinal)
            out.writeVarInt(payload.size)
            out.writeBytes(payload)
        }

        return encodeBase64(out.toByteArray())
    }

    fun decodeCatalog(base64: String): DecodedCatalog {
        val bytes = decodeBase64(base64)
        val reader = ByteReader(bytes, 0, bytes.size)
        for (i in MAGIC.indices) {
            require(reader.readByte() == MAGIC[i].toInt()) { "Invalid builtin overlay catalog magic header." }
        }
        val formatVersion = reader.readVarInt()
        require(formatVersion == FORMAT_VERSION) {
            "Unsupported builtin overlay catalog format version: $formatVersion (expected $FORMAT_VERSION)."
        }

        val stringCount = reader.readVarInt()
        val strings = Array(stringCount) {
            val len = reader.readVarInt()
            reader.readUtf8String(len)
        }

        val typeCount = reader.readVarInt()
        val types = arrayOfNulls<Type>(typeCount)
        for (i in 0 until typeCount) {
            types[i] = readType(reader, strings, types)
        }
        @Suppress("UNCHECKED_CAST")
        val resolvedTypes = types as Array<Type>

        val versionCount = reader.readVarInt()
        val versionEntries = LuaVersion.entries
        val slices = linkedMapOf<LuaVersion, IntRange>()
        repeat(versionCount) {
            val versionOrdinal = reader.readByte()
            val payloadLength = reader.readVarInt()
            val start = reader.position
            val endExclusive = start + payloadLength
            reader.skip(payloadLength)
            if (versionOrdinal in versionEntries.indices) {
                slices[versionEntries[versionOrdinal]] = start until endExclusive
            }
        }
        return DecodedCatalog(bytes, strings, resolvedTypes, slices)
    }

    private class CatalogEncoder {
        private val stringIndex = linkedMapOf<String, Int>()
        val strings = mutableListOf<String>()

        private val typeIndex = linkedMapOf<Type, Int>()
        private val typesInProgress = mutableSetOf<Type>()
        val encodedTypes = mutableListOf<ByteArray>()

        fun internString(value: String): Int =
            stringIndex.getOrPut(value) {
                val id = strings.size
                strings += value
                id
            }

        fun internOptString(value: String?): Int =
            if (value == null) 0 else internString(value) + 1

        fun internOptType(type: Type?): Int =
            if (type == null) 0 else internType(type) + 1

        fun internType(type: Type): Int {
            typeIndex[type]?.let { return it }
            check(typesInProgress.add(type)) { "Cyclic type encountered while encoding builtin catalog: ${type.displayName}" }
            val w = ByteWriter(64)
            when (type) {
                UnknownType -> w.writeByte(TAG_UNKNOWN)
                ErrorType -> w.writeByte(TAG_ERROR)
                NeverType -> w.writeByte(TAG_NEVER)
                is PrimitiveType -> {
                    w.writeByte(TAG_PRIMITIVE)
                    w.writeByte(type.kind.ordinal)
                    val canonical = type.canonicalByKind()
                    w.writeVarInt(internOptString(type.name.takeIf { it != canonical.name }))
                }
                is LiteralType -> {
                    val baseId = internType(type.baseType)
                    w.writeByte(TAG_LITERAL)
                    writeLiteralValue(w, type.value)
                    w.writeVarInt(baseId)
                    val defaultName = LiteralType(type.value, type.baseType).name
                    w.writeVarInt(internOptString(type.name.takeIf { it != defaultName }))
                }
                is CustomType -> {
                    w.writeByte(TAG_CUSTOM)
                    w.writeVarInt(internString(type.name))
                }
                is AliasType -> {
                    val targetId = internType(type.target)
                    w.writeByte(TAG_ALIAS)
                    w.writeVarInt(internString(type.name))
                    w.writeVarInt(targetId)
                }
                is TypeParameterType -> {
                    val constraintId = internOptType(type.constraint)
                    val defaultId = internOptType(type.defaultType)
                    w.writeByte(TAG_TYPE_PARAMETER)
                    w.writeVarInt(internString(type.name))
                    w.writeVarInt(constraintId)
                    w.writeVarInt(defaultId)
                }
                is AppliedType -> {
                    val argIds = type.typeArguments.map(::internType)
                    w.writeByte(TAG_APPLIED)
                    w.writeVarInt(internString(type.baseName))
                    writeIntList(w, argIds)
                    val defaultName = AppliedType(type.baseName, type.typeArguments).name
                    w.writeVarInt(internOptString(type.name.takeIf { it != defaultName }))
                }
                is ArrayType -> {
                    val elemId = internType(type.elementType)
                    w.writeByte(TAG_ARRAY)
                    w.writeVarInt(elemId)
                    val defaultName = ArrayType(type.elementType).name
                    w.writeVarInt(internOptString(type.name.takeIf { it != defaultName }))
                }
                is VarargType -> {
                    val elemId = internType(type.elementType)
                    w.writeByte(TAG_VARARG)
                    w.writeVarInt(elemId)
                    val defaultName = VarargType(type.elementType).name
                    w.writeVarInt(internOptString(type.name.takeIf { it != defaultName }))
                }
                is TupleType -> {
                    val elemIds = type.elementTypes.map(::internType)
                    w.writeByte(TAG_TUPLE)
                    writeIntList(w, elemIds)
                    val defaultName = TupleType(type.elementTypes).name
                    w.writeVarInt(internOptString(type.name.takeIf { it != defaultName }))
                }
                is MultiReturnType -> {
                    val elemIds = type.types.map(::internType)
                    w.writeByte(TAG_MULTI_RETURN)
                    writeIntList(w, elemIds)
                    val defaultName = MultiReturnType(type.types).name
                    w.writeVarInt(internOptString(type.name.takeIf { it != defaultName }))
                }
                is UnionType -> {
                    val memberIds = type.types.map(::internType)
                    w.writeByte(TAG_UNION)
                    writeIntList(w, memberIds)
                    val defaultName = UnionType(type.types).name
                    w.writeVarInt(internOptString(type.name.takeIf { it != defaultName }))
                }
                is IntersectionType -> {
                    val memberIds = type.types.map(::internType)
                    w.writeByte(TAG_INTERSECTION)
                    writeIntList(w, memberIds)
                    val defaultName = IntersectionType(type.types).name
                    w.writeVarInt(internOptString(type.name.takeIf { it != defaultName }))
                }
                is FunctionType -> {
                    val typeParamIds = type.typeParameters.map(::internType)
                    val paramEncoded = type.parameters.map { param ->
                        Triple(
                            internString(param.name),
                            internType(param.type),
                            (if (param.optional) 1 else 0) or (if (param.vararg) 2 else 0)
                        )
                    }
                    val returnId = internType(type.returnType)
                    w.writeByte(TAG_FUNCTION)
                    w.writeVarInt(paramEncoded.size)
                    paramEncoded.forEach { (nameId, paramTypeId, flags) ->
                        w.writeVarInt(nameId)
                        w.writeVarInt(paramTypeId)
                        w.writeByte(flags)
                    }
                    w.writeVarInt(returnId)
                    writeIntList(w, typeParamIds)
                    val defaultName = FunctionType(type.parameters, type.returnType, type.typeParameters).name
                    w.writeVarInt(internOptString(type.name.takeIf { it != defaultName }))
                }
                is OverloadedFunctionType -> {
                    val sigIds = type.callSignatures.map(::internType)
                    w.writeByte(TAG_OVERLOADED_FUNCTION)
                    writeIntList(w, sigIds)
                    val defaultName = OverloadedFunctionType(type.callSignatures).name
                    w.writeVarInt(internOptString(type.name.takeIf { it != defaultName }))
                }
                is TableType -> {
                    val fieldEntries = encodeTypeMapEntries(type.fields)
                    val methodEntries = encodeTypeMapEntries(type.methods)
                    val indexPair = type.indexSignature?.let { internType(it.keyType) to internType(it.valueType) }
                    w.writeByte(TAG_TABLE)
                    writeTypeMapEntries(w, fieldEntries)
                    writeTypeMapEntries(w, methodEntries)
                    if (indexPair == null) {
                        w.writeByte(0)
                    } else {
                        w.writeByte(1)
                        w.writeVarInt(indexPair.first)
                        w.writeVarInt(indexPair.second)
                    }
                    val defaultName = TableType(type.fields, type.methods, type.indexSignature).name
                    w.writeVarInt(internOptString(type.name.takeIf { it != defaultName }))
                }
                is ModuleType -> {
                    val fieldEntries = encodeTypeMapEntries(type.fields)
                    val methodEntries = encodeTypeMapEntries(type.methods)
                    val indexPair = type.indexSignature?.let { internType(it.keyType) to internType(it.valueType) }
                    w.writeByte(TAG_MODULE)
                    w.writeVarInt(internString(type.moduleName))
                    writeTypeMapEntries(w, fieldEntries)
                    writeTypeMapEntries(w, methodEntries)
                    if (indexPair == null) {
                        w.writeByte(0)
                    } else {
                        w.writeByte(1)
                        w.writeVarInt(indexPair.first)
                        w.writeVarInt(indexPair.second)
                    }
                    w.writeVarInt(internOptString(type.name.takeIf { it != type.moduleName }))
                }
                is ClassType -> {
                    val fieldEntries = encodeTypeMapEntries(type.fields)
                    val methodEntries = encodeTypeMapEntries(type.methods)
                    val superClassId = internOptType(type.superClass)
                    val superTypeId = internOptType(type.superType)
                    val typeParamIds = type.typeParameters.map(::internType)
                    val aliasId = internOptType(type.alias)
                    w.writeByte(TAG_CLASS)
                    w.writeVarInt(internString(type.name))
                    writeTypeMapEntries(w, fieldEntries)
                    writeTypeMapEntries(w, methodEntries)
                    w.writeVarInt(superClassId)
                    w.writeVarInt(superTypeId)
                    writeIntList(w, typeParamIds)
                    w.writeVarInt(aliasId)
                    w.writeVarInt(internOptString(type.javaClassName))
                }
                is JavaPrimitiveType -> {
                    w.writeByte(TAG_JAVA_PRIMITIVE)
                    w.writeByte(type.kind.ordinal)
                    val canonical = canonicalJavaPrimitive(type.kind)
                    w.writeVarInt(internOptString(type.name.takeIf { it != canonical.name }))
                }
                is JavaArrayType -> {
                    val elemId = internType(type.elementType)
                    w.writeByte(TAG_JAVA_ARRAY)
                    w.writeVarInt(elemId)
                    w.writeVarInt(type.dimensions)
                    val defaultName = JavaArrayType(type.elementType, type.dimensions).name
                    w.writeVarInt(internOptString(type.name.takeIf { it != defaultName }))
                }
                is JavaClassType -> {
                    val ctorIds = type.constructors.overloads.map(::internType)
                    val staticEntries = encodeTypeMapEntries(type.staticMembers)
                    val instanceEntries = encodeTypeMapEntries(type.instanceMembers)
                    val innerEntries = encodeTypeMapEntries(type.innerClasses)
                    val superClassId = internOptType(type.superClass)
                    val ifaceIds = type.interfaces.map(::internType)
                    val typeParamIds = type.typeParameters.map(::internType)
                    w.writeByte(TAG_JAVA_CLASS)
                    writeJavaTypeName(w, type.javaName)
                    writeIntList(w, ctorIds)
                    writeTypeMapEntries(w, staticEntries)
                    writeTypeMapEntries(w, instanceEntries)
                    writeTypeMapEntries(w, innerEntries)
                    w.writeVarInt(superClassId)
                    writeIntList(w, ifaceIds)
                    writeIntList(w, typeParamIds)
                }
                is JavaInstanceType -> {
                    val classId = internType(type.classType)
                    val argIds = type.typeArguments.map(::internType)
                    w.writeByte(TAG_JAVA_INSTANCE)
                    w.writeVarInt(classId)
                    writeIntList(w, argIds)
                    if (type.javaName == type.classType.javaName) {
                        w.writeByte(0)
                    } else {
                        w.writeByte(1)
                        writeJavaTypeName(w, type.javaName)
                    }
                }
                is JavaConstructorType -> {
                    val sigId = internType(type.signature)
                    val meta = encodeJavaSignatureMetadata(type.signatureMetadata)
                    w.writeByte(TAG_JAVA_CONSTRUCTOR)
                    writeJavaTypeName(w, type.owner)
                    w.writeVarInt(sigId)
                    writeJavaSignatureMetadata(w, meta)
                    w.writeByte(type.visibility.ordinal)
                }
                is JavaStaticMemberType -> {
                    val valId = internType(type.valueType)
                    val metas = type.signatureMetadata.map(::encodeJavaSignatureMetadata)
                    w.writeByte(TAG_JAVA_STATIC_MEMBER)
                    writeJavaTypeName(w, type.owner)
                    w.writeVarInt(internString(type.memberName))
                    w.writeVarInt(valId)
                    w.writeByte(type.memberKind.ordinal)
                    w.writeByte(type.visibility.ordinal)
                    w.writeVarInt(metas.size)
                    metas.forEach { writeJavaSignatureMetadata(w, it) }
                }
                is JavaInstanceMemberType -> {
                    val valId = internType(type.valueType)
                    val metas = type.signatureMetadata.map(::encodeJavaSignatureMetadata)
                    w.writeByte(TAG_JAVA_INSTANCE_MEMBER)
                    writeJavaTypeName(w, type.owner)
                    w.writeVarInt(internString(type.memberName))
                    w.writeVarInt(valId)
                    w.writeByte(type.memberKind.ordinal)
                    w.writeByte(type.visibility.ordinal)
                    w.writeVarInt(metas.size)
                    metas.forEach { writeJavaSignatureMetadata(w, it) }
                }
                is JavaOverloadType -> {
                    val sigIds = type.callSignatures.map(::internType)
                    val metas = type.signatureMetadata.map(::encodeJavaSignatureMetadata)
                    w.writeByte(TAG_JAVA_OVERLOAD)
                    writeJavaTypeName(w, type.javaName)
                    w.writeVarInt(internString(type.overloadName))
                    writeIntList(w, sigIds)
                    w.writeVarInt(metas.size)
                    metas.forEach { writeJavaSignatureMetadata(w, it) }
                    val defaultName = "${type.javaName.canonicalName}.${type.overloadName}"
                    w.writeVarInt(internOptString(type.name.takeIf { it != defaultName }))
                }
            }
            typesInProgress.remove(type)
            val id = encodedTypes.size
            encodedTypes += w.toByteArray()
            typeIndex[type] = id
            return id
        }

        private fun encodeTypeMapEntries(map: Map<String, Type>): List<Pair<Int, Int>> =
            map.entries.map { (k, v) -> internString(k) to internType(v) }

        private fun writeTypeMapEntries(w: ByteWriter, entries: List<Pair<Int, Int>>) {
            w.writeVarInt(entries.size)
            entries.forEach { (k, v) ->
                w.writeVarInt(k)
                w.writeVarInt(v)
            }
        }

        private fun writeIntList(w: ByteWriter, list: List<Int>) {
            w.writeVarInt(list.size)
            list.forEach(w::writeVarInt)
        }

        private fun writeLiteralValue(w: ByteWriter, value: Any?) {
            when (value) {
                null -> w.writeByte(LIT_NULL)
                is String -> {
                    w.writeByte(LIT_STRING)
                    w.writeVarInt(internString(value))
                }
                is Boolean -> {
                    w.writeByte(LIT_BOOLEAN)
                    w.writeByte(if (value) 1 else 0)
                }
                is Int -> {
                    w.writeByte(LIT_INT)
                    w.writeInt32(value)
                }
                is Long -> {
                    w.writeByte(LIT_LONG)
                    w.writeInt64(value)
                }
                is Double -> {
                    w.writeByte(LIT_DOUBLE)
                    w.writeInt64(value.toRawBits())
                }
                is Float -> {
                    w.writeByte(LIT_FLOAT)
                    w.writeInt32(value.toRawBits())
                }
                else -> error("Unsupported LiteralType value: ${value::class}")
            }
        }

        private fun writeJavaTypeName(w: ByteWriter, name: JavaTypeName) {
            w.writeVarInt(internString(name.packageName))
            w.writeVarInt(name.simpleNames.size)
            name.simpleNames.forEach { w.writeVarInt(internString(it)) }
            w.writeVarInt(internString(name.binaryName))
            w.writeVarInt(internString(name.canonicalName))
        }

        private data class EncodedJavaSignatureMeta(
            val isVarArgs: Boolean,
            val typeParamIds: List<Int>,
            val genericParamIds: List<Int>,
            val genericReturnOptId: Int
        )

        private fun encodeJavaSignatureMetadata(meta: JavaSignatureMetadata): EncodedJavaSignatureMeta =
            EncodedJavaSignatureMeta(
                isVarArgs = meta.isVarArgs,
                typeParamIds = meta.typeParameters.map(::internType),
                genericParamIds = meta.genericParameterTypeNames.map(::internString),
                genericReturnOptId = internOptString(meta.genericReturnTypeName)
            )

        private fun writeJavaSignatureMetadata(w: ByteWriter, meta: EncodedJavaSignatureMeta) {
            w.writeByte(if (meta.isVarArgs) 1 else 0)
            writeIntList(w, meta.typeParamIds)
            writeIntList(w, meta.genericParamIds)
            w.writeVarInt(meta.genericReturnOptId)
        }

        fun encodeOverlayPayload(overlay: BuiltinOverlaySnapshot): ByteArray {
            val w = ByteWriter(8192)
            // Globals
            val globals = overlay.globals
            w.writeVarInt(internString(globals.path.value))
            writeFileEntry(w, globals.file)
            w.writeVarInt(globals.globalNames.size)
            globals.globalNames.forEach { w.writeVarInt(internString(it)) }
            w.writeVarInt(globals.moduleFieldNames.size)
            globals.moduleFieldNames.forEach { (moduleName, fields) ->
                w.writeVarInt(internString(moduleName))
                w.writeVarInt(fields.size)
                fields.forEach { w.writeVarInt(internString(it)) }
            }
            w.writeVarInt(internString(globals.metadataFingerprint))

            // Provider modules (preserving exact LinkedHashMap insertion order)
            w.writeVarInt(overlay.providerModules.size)
            overlay.providerModules.forEach { (path, provider) ->
                w.writeVarInt(internString(path.value))
                w.writeVarInt(internString(provider.moduleName))
                writeFileEntry(w, provider.file)
            }
            return w.toByteArray()
        }

        private fun writeFileEntry(
            w: ByteWriter,
            file: io.github.dingyi222666.luaparser.semantic.workspace.WorkspaceSnapshot.FileSnapshot
        ) {
            w.writeVarInt(internOptString(file.cacheKey))
            w.writeVarInt(internOptString(file.factsSignature))

            val fp = file.publicFingerprint
            if (fp == null) {
                w.writeByte(0)
            } else {
                w.writeByte(1)
                w.writeVarInt(fp.providedModuleNames.size)
                fp.providedModuleNames.forEach { w.writeVarInt(internString(it)) }
                w.writeVarInt(internString(fp.value))
                w.writeVarInt(internString(fp.globalSymbolsFingerprint))
                w.writeVarInt(fp.globalWriteNames.size)
                fp.globalWriteNames.forEach { w.writeVarInt(internString(it)) }
            }

            val surface = file.moduleExportSurface
            if (surface == null) {
                w.writeByte(0)
            } else {
                w.writeByte(1)
                val moduleTypeId = internType(surface.moduleType)
                w.writeVarInt(moduleTypeId)
                w.writeByte(surface.sourceForm.ordinal)
                w.writeByte(if (surface.hasSeeAllFallback) 1 else 0)
                w.writeByte(surface.moduleEnvironmentMode?.let { it.ordinal + 1 } ?: 0)
                w.writeVarInt(surface.members.size)
                surface.members.forEach { member ->
                    val nameId = internString(member.name)
                    val typeId = internType(member.type)
                    w.writeVarInt(nameId)
                    if (member.exportPath.size == 1 && member.exportPath[0] == member.name) {
                        // Shorthand: 0 means exportPath == listOf(name)
                        w.writeVarInt(0)
                    } else {
                        w.writeVarInt(member.exportPath.size)
                        member.exportPath.forEach { w.writeVarInt(internString(it)) }
                    }
                    w.writeByte(member.kind.ordinal)
                    w.writeVarInt(typeId)
                    val range = member.range
                    if (range == null) {
                        w.writeByte(0)
                    } else {
                        w.writeByte(1)
                        w.writeVarInt(range.start.line)
                        w.writeVarInt(range.start.column)
                        w.writeVarInt(range.end.line)
                        w.writeVarInt(range.end.column)
                    }
                }
            }
        }
    }

    private fun readOverlay(
        version: LuaVersion,
        r: ByteReader,
        strings: Array<String>,
        types: Array<Type>
    ): PrecompiledOverlay {
        val globalsPath = VirtualPath.of(strings[r.readVarInt()])
        val globalsFile = readFileEntry(r, strings, types)
        val globalNamesCount = r.readVarInt()
        val globalNames = LinkedHashSet<String>(globalNamesCount * 2)
        repeat(globalNamesCount) { globalNames += strings[r.readVarInt()] }

        val moduleFieldCount = r.readVarInt()
        val moduleFieldNames = LinkedHashMap<String, Set<String>>(moduleFieldCount * 2)
        repeat(moduleFieldCount) {
            val moduleName = strings[r.readVarInt()]
            val fieldCount = r.readVarInt()
            val fields = LinkedHashSet<String>(fieldCount * 2)
            repeat(fieldCount) { fields += strings[r.readVarInt()] }
            moduleFieldNames[moduleName] = fields
        }
        val metadataFingerprint = strings[r.readVarInt()]

        val globals = PrecompiledGlobals(
            path = globalsPath,
            file = globalsFile,
            globalNames = globalNames,
            moduleFieldNames = moduleFieldNames,
            metadataFingerprint = metadataFingerprint
        )

        val moduleCount = r.readVarInt()
        val modules = ArrayList<PrecompiledProviderModule>(moduleCount)
        repeat(moduleCount) {
            val path = VirtualPath.of(strings[r.readVarInt()])
            val moduleName = strings[r.readVarInt()]
            val file = readFileEntry(r, strings, types)
            modules += PrecompiledProviderModule(path, moduleName, file)
        }

        return PrecompiledOverlay(version, modules, globals)
    }

    private fun readFileEntry(
        r: ByteReader,
        strings: Array<String>,
        types: Array<Type>
    ): PrecompiledFileData {
        val cacheKey = readOptString(r, strings)
        val factsSignature = readOptString(r, strings)

        val publicFingerprint = if (r.readByte() == 0) {
            null
        } else {
            val providedCount = r.readVarInt()
            val provided = LinkedHashSet<String>(providedCount * 2)
            repeat(providedCount) { provided += strings[r.readVarInt()] }
            val value = strings[r.readVarInt()]
            val globalSymbolsFingerprint = strings[r.readVarInt()]
            val writeCount = r.readVarInt()
            val writes = if (writeCount == 0) emptySet() else LinkedHashSet<String>(writeCount * 2).apply {
                repeat(writeCount) { add(strings[r.readVarInt()]) }
            }
            WorkspacePublicFingerprint(
                providedModuleNames = provided,
                value = value,
                globalSymbolsFingerprint = globalSymbolsFingerprint,
                globalWriteNames = writes
            )
        }

        val moduleExportSurface = if (r.readByte() == 0) {
            null
        } else {
            val moduleType = types[r.readVarInt()] as ModuleType
            val sourceForm = ModuleExportSurface.SourceForm.entries[r.readByte()]
            val hasSeeAllFallback = r.readByte() != 0
            val envModeOrd = r.readByte()
            val envMode = if (envModeOrd == 0) null else ModuleEnvironmentMode.entries[envModeOrd - 1]
            val memberCount = r.readVarInt()
            val members = ArrayList<ModuleExportSurface.MemberExport>(memberCount)
            val symbolKinds = SymbolKind.entries
            repeat(memberCount) {
                val name = strings[r.readVarInt()]
                val pathSize = r.readVarInt()
                val exportPath = if (pathSize == 0) {
                    listOf(name)
                } else {
                    List(pathSize) { strings[r.readVarInt()] }
                }
                val kind = symbolKinds[r.readByte()]
                val type = types[r.readVarInt()]
                val range = if (r.readByte() == 0) {
                    null
                } else {
                    Range(
                        Position(r.readVarInt(), r.readVarInt()),
                        Position(r.readVarInt(), r.readVarInt())
                    )
                }
                members += ModuleExportSurface.MemberExport(name, exportPath, kind, type, range)
            }
            ModuleExportSurface(
                moduleType = moduleType,
                sourceForm = sourceForm,
                hasSeeAllFallback = hasSeeAllFallback,
                moduleEnvironmentMode = envMode,
                members = members
            )
        }

        return PrecompiledFileData(cacheKey, factsSignature, moduleExportSurface, publicFingerprint)
    }

    private fun readType(r: ByteReader, strings: Array<String>, types: Array<Type?>): Type {
        return when (val tag = r.readByte()) {
            TAG_UNKNOWN -> UnknownType
            TAG_ERROR -> ErrorType
            TAG_NEVER -> NeverType
            TAG_PRIMITIVE -> {
                val kind = PrimitiveType.Kind.entries[r.readByte()]
                val customName = readOptString(r, strings)
                val canonical = PrimitiveType("", kind).canonicalByKind()
                if (customName == null) canonical else PrimitiveType(customName, kind)
            }
            TAG_LITERAL -> {
                val value: Any? = when (val litKind = r.readByte()) {
                    LIT_NULL -> null
                    LIT_STRING -> strings[r.readVarInt()]
                    LIT_BOOLEAN -> r.readByte() != 0
                    LIT_INT -> r.readInt32()
                    LIT_LONG -> r.readInt64()
                    LIT_DOUBLE -> Double.fromBits(r.readInt64())
                    LIT_FLOAT -> Float.fromBits(r.readInt32())
                    else -> error("Unknown literal value tag: $litKind")
                }
                val baseType = types[r.readVarInt()] as PrimitiveType
                val customName = readOptString(r, strings)
                if (customName == null) LiteralType(value, baseType) else LiteralType(value, baseType, customName)
            }
            TAG_CUSTOM -> CustomType(strings[r.readVarInt()])
            TAG_ALIAS -> AliasType(strings[r.readVarInt()], types[r.readVarInt()]!!)
            TAG_TYPE_PARAMETER -> TypeParameterType(
                name = strings[r.readVarInt()],
                constraint = readOptType(r, types),
                defaultType = readOptType(r, types)
            )
            TAG_APPLIED -> {
                val baseName = strings[r.readVarInt()]
                val args = readTypeList(r, types)
                val customName = readOptString(r, strings)
                if (customName == null) AppliedType(baseName, args) else AppliedType(baseName, args, customName)
            }
            TAG_ARRAY -> {
                val elem = types[r.readVarInt()]!!
                val customName = readOptString(r, strings)
                if (customName == null) ArrayType(elem) else ArrayType(elem, customName)
            }
            TAG_VARARG -> {
                val elem = types[r.readVarInt()]!!
                val customName = readOptString(r, strings)
                if (customName == null) VarargType(elem) else VarargType(elem, customName)
            }
            TAG_TUPLE -> {
                val elems = readTypeList(r, types)
                val customName = readOptString(r, strings)
                if (customName == null) TupleType(elems) else TupleType(elems, customName)
            }
            TAG_MULTI_RETURN -> {
                val elems = readTypeList(r, types)
                val customName = readOptString(r, strings)
                if (customName == null) MultiReturnType(elems) else MultiReturnType(elems, customName)
            }
            TAG_UNION -> {
                val count = r.readVarInt()
                val set = LinkedHashSet<Type>(count * 2)
                repeat(count) { set += types[r.readVarInt()]!! }
                val customName = readOptString(r, strings)
                if (customName == null) UnionType(set) else UnionType(set, customName)
            }
            TAG_INTERSECTION -> {
                val count = r.readVarInt()
                val set = LinkedHashSet<Type>(count * 2)
                repeat(count) { set += types[r.readVarInt()]!! }
                val customName = readOptString(r, strings)
                if (customName == null) IntersectionType(set) else IntersectionType(set, customName)
            }
            TAG_FUNCTION -> {
                val paramCount = r.readVarInt()
                val params = if (paramCount == 0) emptyList() else List(paramCount) {
                    val pName = strings[r.readVarInt()]
                    val pType = types[r.readVarInt()]!!
                    val flags = r.readByte()
                    FunctionParameter(
                        name = pName,
                        type = pType,
                        optional = (flags and 1) != 0,
                        vararg = (flags and 2) != 0
                    )
                }
                val returnType = types[r.readVarInt()]!!
                val tpCount = r.readVarInt()
                val typeParams = if (tpCount == 0) emptyList() else List(tpCount) {
                    types[r.readVarInt()] as TypeParameterType
                }
                val customName = readOptString(r, strings)
                if (customName == null) FunctionType(params, returnType, typeParams)
                else FunctionType(params, returnType, typeParams, customName)
            }
            TAG_OVERLOADED_FUNCTION -> {
                val count = r.readVarInt()
                val sigs = List(count) { types[r.readVarInt()] as FunctionType }
                val customName = readOptString(r, strings)
                if (customName == null) OverloadedFunctionType(sigs) else OverloadedFunctionType(sigs, customName)
            }
            TAG_TABLE -> {
                val fields = readTypeMap(r, strings, types)
                val methods = readTypeMap(r, strings, types)
                val indexSig = if (r.readByte() == 0) null
                    else TableType.IndexSignature(types[r.readVarInt()]!!, types[r.readVarInt()]!!)
                val customName = readOptString(r, strings)
                if (customName == null) TableType(fields, methods, indexSig)
                else TableType(fields, methods, indexSig, customName)
            }
            TAG_MODULE -> {
                val moduleName = strings[r.readVarInt()]
                val fields = readTypeMap(r, strings, types)
                val methods = readTypeMap(r, strings, types)
                val indexSig = if (r.readByte() == 0) null
                    else ModuleType.IndexSignature(types[r.readVarInt()]!!, types[r.readVarInt()]!!)
                val customName = readOptString(r, strings)
                if (customName == null) ModuleType(moduleName, fields, methods, indexSig)
                else ModuleType(moduleName, fields, methods, indexSig, customName)
            }
            TAG_CLASS -> {
                val name = strings[r.readVarInt()]
                val fields = readTypeMap(r, strings, types)
                val methods = readTypeMap(r, strings, types)
                val superClass = readOptType(r, types) as ClassType?
                val superType = readOptType(r, types)
                val tpCount = r.readVarInt()
                val typeParams = if (tpCount == 0) emptyList() else List(tpCount) {
                    types[r.readVarInt()] as TypeParameterType
                }
                val alias = readOptType(r, types) as AliasType?
                val javaClassName = readOptString(r, strings)
                ClassType(
                    name = name,
                    fields = fields,
                    methods = methods,
                    superClass = superClass,
                    superType = superType,
                    typeParameters = typeParams,
                    alias = alias,
                    javaClassName = javaClassName
                )
            }
            TAG_JAVA_PRIMITIVE -> {
                val kind = JavaPrimitiveType.Kind.entries[r.readByte()]
                val customName = readOptString(r, strings)
                val canonical = canonicalJavaPrimitive(kind)
                if (customName == null) canonical else JavaPrimitiveType(customName, kind)
            }
            TAG_JAVA_ARRAY -> {
                val elem = types[r.readVarInt()]!!
                val dims = r.readVarInt()
                val customName = readOptString(r, strings)
                if (customName == null) JavaArrayType(elem, dims) else JavaArrayType(elem, dims, customName)
            }
            TAG_JAVA_CLASS -> {
                val javaName = readJavaTypeName(r, strings)
                val ctorCount = r.readVarInt()
                val ctors = if (ctorCount == 0) emptyList() else List(ctorCount) {
                    types[r.readVarInt()] as JavaConstructorType
                }
                val statics = readTypedMap<JavaStaticMemberType>(r, strings, types)
                val instances = readTypedMap<JavaInstanceMemberType>(r, strings, types)
                val inners = readTypedMap<JavaClassType>(r, strings, types)
                val superClass = readOptType(r, types) as JavaClassType?
                val ifaceCount = r.readVarInt()
                val ifaces = if (ifaceCount == 0) emptyList() else List(ifaceCount) {
                    types[r.readVarInt()] as JavaClassType
                }
                val tpCount = r.readVarInt()
                val typeParams = if (tpCount == 0) emptyList() else List(tpCount) {
                    types[r.readVarInt()] as TypeParameterType
                }
                JavaClassType(
                    javaName = javaName,
                    constructors = JavaOverloadSet(ctors),
                    staticMembers = statics,
                    instanceMembers = instances,
                    innerClasses = inners,
                    superClass = superClass,
                    interfaces = ifaces,
                    typeParameters = typeParams
                )
            }
            TAG_JAVA_INSTANCE -> {
                val classType = types[r.readVarInt()] as JavaClassType
                val args = readTypeList(r, types)
                val javaName = if (r.readByte() == 0) classType.javaName else readJavaTypeName(r, strings)
                JavaInstanceType(classType, args, javaName)
            }
            TAG_JAVA_CONSTRUCTOR -> {
                val owner = readJavaTypeName(r, strings)
                val sig = types[r.readVarInt()] as FunctionType
                val meta = readJavaSignatureMetadata(r, strings, types)
                val visibility = JavaVisibility.entries[r.readByte()]
                JavaConstructorType(owner, sig, meta, visibility)
            }
            TAG_JAVA_STATIC_MEMBER -> {
                val owner = readJavaTypeName(r, strings)
                val memberName = strings[r.readVarInt()]
                val valType = types[r.readVarInt()]!!
                val memberKind = JavaMemberKind.entries[r.readByte()]
                val visibility = JavaVisibility.entries[r.readByte()]
                val metaCount = r.readVarInt()
                val metas = if (metaCount == 0) emptyList() else List(metaCount) {
                    readJavaSignatureMetadata(r, strings, types)
                }
                JavaStaticMemberType(owner, memberName, valType, memberKind, visibility, metas)
            }
            TAG_JAVA_INSTANCE_MEMBER -> {
                val owner = readJavaTypeName(r, strings)
                val memberName = strings[r.readVarInt()]
                val valType = types[r.readVarInt()]!!
                val memberKind = JavaMemberKind.entries[r.readByte()]
                val visibility = JavaVisibility.entries[r.readByte()]
                val metaCount = r.readVarInt()
                val metas = if (metaCount == 0) emptyList() else List(metaCount) {
                    readJavaSignatureMetadata(r, strings, types)
                }
                JavaInstanceMemberType(owner, memberName, valType, memberKind, visibility, metas)
            }
            TAG_JAVA_OVERLOAD -> {
                val javaName = readJavaTypeName(r, strings)
                val overloadName = strings[r.readVarInt()]
                val sigCount = r.readVarInt()
                val sigs = List(sigCount) { types[r.readVarInt()] as FunctionType }
                val metaCount = r.readVarInt()
                val metas = if (metaCount == 0) emptyList() else List(metaCount) {
                    readJavaSignatureMetadata(r, strings, types)
                }
                val customName = readOptString(r, strings)
                if (customName == null) JavaOverloadType(javaName, overloadName, sigs, metas)
                else JavaOverloadType(javaName, overloadName, sigs, metas, customName)
            }
            else -> error("Unknown builtin overlay type tag: $tag")
        }
    }

    private fun readOptString(r: ByteReader, strings: Array<String>): String? {
        val raw = r.readVarInt()
        return if (raw == 0) null else strings[raw - 1]
    }

    private fun readOptType(r: ByteReader, types: Array<Type?>): Type? {
        val raw = r.readVarInt()
        return if (raw == 0) null else types[raw - 1]!!
    }

    private fun readTypeList(r: ByteReader, types: Array<Type?>): List<Type> {
        val count = r.readVarInt()
        if (count == 0) return emptyList()
        return List(count) { types[r.readVarInt()]!! }
    }

    private fun readTypeMap(r: ByteReader, strings: Array<String>, types: Array<Type?>): Map<String, Type> {
        val count = r.readVarInt()
        if (count == 0) return emptyMap()
        val map = LinkedHashMap<String, Type>(count * 2)
        repeat(count) {
            map[strings[r.readVarInt()]] = types[r.readVarInt()]!!
        }
        return map
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Type> readTypedMap(r: ByteReader, strings: Array<String>, types: Array<Type?>): Map<String, T> {
        val count = r.readVarInt()
        if (count == 0) return emptyMap()
        val map = LinkedHashMap<String, T>(count * 2)
        repeat(count) {
            map[strings[r.readVarInt()]] = types[r.readVarInt()] as T
        }
        return map
    }

    private fun readJavaTypeName(r: ByteReader, strings: Array<String>): JavaTypeName {
        val pkg = strings[r.readVarInt()]
        val simpleCount = r.readVarInt()
        val simples = List(simpleCount) { strings[r.readVarInt()] }
        val binary = strings[r.readVarInt()]
        val canonical = strings[r.readVarInt()]
        return JavaTypeName(pkg, simples, binary, canonical)
    }

    private fun readJavaSignatureMetadata(
        r: ByteReader,
        strings: Array<String>,
        types: Array<Type?>
    ): JavaSignatureMetadata {
        val isVarArgs = r.readByte() != 0
        val tpCount = r.readVarInt()
        val typeParams = if (tpCount == 0) emptyList() else List(tpCount) {
            types[r.readVarInt()] as TypeParameterType
        }
        val gpCount = r.readVarInt()
        val genericParams = if (gpCount == 0) emptyList() else List(gpCount) { strings[r.readVarInt()] }
        val genericReturn = readOptString(r, strings)
        return JavaSignatureMetadata(isVarArgs, typeParams, genericParams, genericReturn)
    }

    private fun canonicalJavaPrimitive(kind: JavaPrimitiveType.Kind): JavaPrimitiveType = when (kind) {
        JavaPrimitiveType.Kind.BOOLEAN -> JavaPrimitiveType.BOOLEAN
        JavaPrimitiveType.Kind.BYTE -> JavaPrimitiveType.BYTE
        JavaPrimitiveType.Kind.CHAR -> JavaPrimitiveType.CHAR
        JavaPrimitiveType.Kind.SHORT -> JavaPrimitiveType.SHORT
        JavaPrimitiveType.Kind.INT -> JavaPrimitiveType.INT
        JavaPrimitiveType.Kind.LONG -> JavaPrimitiveType.LONG
        JavaPrimitiveType.Kind.FLOAT -> JavaPrimitiveType.FLOAT
        JavaPrimitiveType.Kind.DOUBLE -> JavaPrimitiveType.DOUBLE
        JavaPrimitiveType.Kind.VOID -> JavaPrimitiveType.VOID
    }

    // --- Compact ByteWriter / ByteReader ---

    private class ByteWriter(initialCapacity: Int = 256) {
        private var buf = ByteArray(initialCapacity)
        private var pos = 0

        private fun ensure(additional: Int) {
            val needed = pos + additional
            if (needed <= buf.size) return
            var newSize = buf.size * 2
            while (newSize < needed) newSize *= 2
            buf = buf.copyOf(newSize)
        }

        fun writeByte(value: Int) {
            ensure(1)
            buf[pos++] = value.toByte()
        }

        fun writeBytes(bytes: ByteArray) {
            ensure(bytes.size)
            bytes.copyInto(buf, pos)
            pos += bytes.size
        }

        fun writeVarInt(value: Int) {
            var v = value
            ensure(5)
            while ((v and -0x80) != 0) {
                buf[pos++] = ((v and 0x7F) or 0x80).toByte()
                v = v ushr 7
            }
            buf[pos++] = v.toByte()
        }

        fun writeInt32(value: Int) {
            ensure(4)
            buf[pos++] = (value ushr 24).toByte()
            buf[pos++] = (value ushr 16).toByte()
            buf[pos++] = (value ushr 8).toByte()
            buf[pos++] = value.toByte()
        }

        fun writeInt64(value: Long) {
            ensure(8)
            buf[pos++] = (value ushr 56).toByte()
            buf[pos++] = (value ushr 48).toByte()
            buf[pos++] = (value ushr 40).toByte()
            buf[pos++] = (value ushr 32).toByte()
            buf[pos++] = (value ushr 24).toByte()
            buf[pos++] = (value ushr 16).toByte()
            buf[pos++] = (value ushr 8).toByte()
            buf[pos++] = value.toByte()
        }

        fun toByteArray(): ByteArray = buf.copyOf(pos)
    }

    private class ByteReader(
        private val buf: ByteArray,
        start: Int,
        private val endExclusive: Int
    ) {
        var position: Int = start
            private set

        fun skip(count: Int) {
            position += count
            check(position <= endExclusive) { "Unexpected EOF while skipping $count bytes." }
        }

        fun readByte(): Int {
            check(position < endExclusive) { "Unexpected EOF in builtin catalog." }
            return buf[position++].toInt() and 0xFF
        }

        fun readVarInt(): Int {
            var result = 0
            var shift = 0
            while (true) {
                val b = readByte()
                result = result or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
                check(shift <= 35) { "Malformed varint in builtin catalog." }
            }
        }

        fun readInt32(): Int {
            val b0 = readByte()
            val b1 = readByte()
            val b2 = readByte()
            val b3 = readByte()
            return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
        }

        fun readInt64(): Long {
            val hi = readInt32().toLong() and 0xFFFFFFFFL
            val lo = readInt32().toLong() and 0xFFFFFFFFL
            return (hi shl 32) or lo
        }

        fun readUtf8String(byteLen: Int): String {
            val start = position
            val end = start + byteLen
            check(end <= endExclusive) { "Unexpected EOF reading UTF-8 string of length $byteLen." }
            position = end
            return buf.decodeToString(start, end)
        }
    }

    // --- Pure-Kotlin RFC 4648 Base64 (zero platform dependencies) ---

    private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    private val BASE64_DECODE_TABLE = IntArray(128) { -1 }.apply {
        for (i in BASE64_ALPHABET.indices) {
            this[BASE64_ALPHABET[i].code] = i
        }
    }

    private fun encodeBase64(data: ByteArray): String {
        val out = CharArray(((data.size + 2) / 3) * 4)
        var i = 0
        var o = 0
        val len = data.size
        while (i + 2 < len) {
            val b0 = data[i++].toInt() and 0xFF
            val b1 = data[i++].toInt() and 0xFF
            val b2 = data[i++].toInt() and 0xFF
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out[o++] = BASE64_ALPHABET[(triple ushr 18) and 0x3F]
            out[o++] = BASE64_ALPHABET[(triple ushr 12) and 0x3F]
            out[o++] = BASE64_ALPHABET[(triple ushr 6) and 0x3F]
            out[o++] = BASE64_ALPHABET[triple and 0x3F]
        }
        val remaining = len - i
        if (remaining == 1) {
            val b0 = data[i].toInt() and 0xFF
            out[o++] = BASE64_ALPHABET[b0 ushr 2]
            out[o++] = BASE64_ALPHABET[(b0 and 0x03) shl 4]
            out[o++] = '='
            out[o] = '='
        } else if (remaining == 2) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = data[i + 1].toInt() and 0xFF
            out[o++] = BASE64_ALPHABET[b0 ushr 2]
            out[o++] = BASE64_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)]
            out[o++] = BASE64_ALPHABET[(b1 and 0x0F) shl 2]
            out[o] = '='
        }
        return out.concatToString()
    }

    private fun decodeBase64(input: String): ByteArray {
        val len = input.length
        var validCount = 0
        var padCount = 0
        for (i in 0 until len) {
            val ch = input[i]
            if (ch == '=') {
                padCount++
            } else if (ch > ' ') {
                validCount++
            }
        }
        val totalQuartets = (validCount + padCount) / 4
        val outLen = totalQuartets * 3 - padCount
        val out = ByteArray(outLen)
        var outPos = 0
        var acc = 0
        var accBits = 0
        for (i in 0 until len) {
            val code = input[i].code
            if (code <= 32 || code == '='.code) continue
            val value = if (code < 128) BASE64_DECODE_TABLE[code] else -1
            require(value >= 0) { "Invalid Base64 character at index $i: '${input[i]}'" }
            acc = (acc shl 6) or value
            accBits += 6
            if (accBits >= 8) {
                accBits -= 8
                if (outPos < outLen) {
                    out[outPos++] = ((acc ushr accBits) and 0xFF).toByte()
                }
            }
        }
        return out
    }
}
