package io.github.dingyi222666.luaparser.interop.dex

/**
 * Lazy, random-access, thread-safe reader for Dalvik Executable format (DEX 035/037/038/039).
 *
 * Unlike [parseDex], which eagerly decodes every string, type, proto, field, method and
 * class_def in the file, [DexFile.open] performs only O(T + C) integer validation and
 * indexing without decoding a single string. Class lookups, direct-inner-class queries,
 * and class metadata decoding happen on demand and are memoized lock-free.
 *
 * Thread safety: all raw byte reads are purely offset-based over immutable [bytes];
 * memoization arrays transition monotonically from `null` to immutable published values
 * (or [INVALID_SENTINEL]), and secondary indexes use [LazyThreadSafetyMode.PUBLICATION].
 */
class DexFile private constructor(
    private val bytes: ByteArray,
    private val stringIdsSize: Int,
    private val stringIdsOff: Int,
    private val typeIdsSize: Int,
    private val typeIdsOff: Int,
    private val protoIdsSize: Int,
    private val protoIdsOff: Int,
    private val fieldIdsSize: Int,
    private val fieldIdsOff: Int,
    private val methodIdsSize: Int,
    private val methodIdsOff: Int,
    private val classDefsSize: Int,
    private val classDefsOff: Int,
    private val typeToClassDef: IntArray,
    val isTypeIdsSorted: Boolean,
    val classCount: Int
) {
    val stringCount: Int get() = stringIdsSize
    val typeCount: Int get() = typeIdsSize
    val classDefCount: Int get() = classDefsSize

    private val stringCache = arrayOfNulls<Any>(stringIdsSize)
    private val typeCache = arrayOfNulls<Any>(typeIdsSize)
    private val protoCache = arrayOfNulls<Any>(protoIdsSize)
    private val classCache = arrayOfNulls<Any>(classDefsSize)

    private class ProtoInfo(
        val returnDescriptor: String,
        val parameterDescriptors: List<String>
    )

    private val unsortedBinaryNameToTypeIndex: Map<String, Int> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val map = HashMap<String, Int>(typeIdsSize * 4 / 3 + 1)
        for (i in 0 until typeIdsSize) {
            val descriptor = typeDescriptor(i) ?: continue
            val binaryName = descriptorToBinaryName(descriptor)
            if (!map.containsKey(binaryName)) {
                map[binaryName] = i
            }
        }
        map
    }

    private val unsortedDirectChildren: Map<String, List<String>> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val map = HashMap<String, MutableList<String>>()
        for (i in 0 until typeIdsSize) {
            if (typeToClassDef[i] < 0) continue
            val descriptor = typeDescriptor(i) ?: continue
            val binaryName = descriptorToBinaryName(descriptor)
            val dollar = binaryName.lastIndexOf('$')
            if (dollar <= 0) continue
            val parent = binaryName.substring(0, dollar)
            map.getOrPut(parent) { mutableListOf() }.add(binaryName)
        }
        map
    }

    /**
     * Compact simple-alias index built lazily on first [findClassDefBySimpleAlias] call.
     * Scans only `class_defs` descriptors; stores [AMBIGUOUS_CLASS_DEF] (`-2`) when two
     * distinct classes share the same simple name.
     */
    private val simpleAliasIndex: Map<String, Int> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        buildSimpleAliasIndex()
    }

    /**
     * O(log T) zero-allocation lookup of the `type_ids` index for [slashBinaryName]
     * (e.g. `android/app/Activity`), or [NOT_FOUND] (`-1`) if absent.
     */
    fun findTypeIndexBySlashBinaryName(slashBinaryName: String): Int {
        if (slashBinaryName.isEmpty() || typeIdsSize == 0) return NOT_FOUND
        if (isTypeIdsSorted && isAscii(slashBinaryName)) {
            var lo = 0
            var hi = typeIdsSize - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmp = compareTypeDescriptorToClass(mid, slashBinaryName)
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> return mid
                }
            }
            return NOT_FOUND
        }
        return unsortedBinaryNameToTypeIndex[slashBinaryName] ?: NOT_FOUND
    }

    /**
     * Returns the `class_defs` index declaring [slashBinaryName], or [NOT_FOUND] (`-1`).
     */
    fun findClassDefIndex(slashBinaryName: String): Int {
        val typeIdx = findTypeIndexBySlashBinaryName(slashBinaryName)
        return if (typeIdx >= 0) typeToClassDef[typeIdx] else NOT_FOUND
    }

    /**
     * Returns the decoded [DexClass] for [slashBinaryName] (e.g. `android/app/Activity`),
     * or null if not declared in this dex.
     */
    fun findClassBySlashBinaryName(slashBinaryName: String): DexClass? {
        val classDefIdx = findClassDefIndex(slashBinaryName)
        return if (classDefIdx >= 0) decodeClass(classDefIdx) else null
    }

    /**
     * O(log T + k) lookup of direct `$` child classes declared in this dex for
     * [parentSlashBinaryName] (e.g. `android/view/View` -> `android/view/View$OnClickListener`).
     * Grandchildren (`Outer$Inner$Deep`) are excluded.
     */
    fun directChildBinaryNames(parentSlashBinaryName: String): List<String> {
        if (parentSlashBinaryName.isEmpty() || typeIdsSize == 0) return emptyList()
        if (!isTypeIdsSorted || !isAscii(parentSlashBinaryName)) {
            return unsortedDirectChildren[parentSlashBinaryName].orEmpty()
        }
        // Lower-bound binary search for prefix 'L' + parentSlashBinaryName + '$'
        var lo = 0
        var hi = typeIdsSize
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (compareTypeDescriptorToInnerPrefix(mid, parentSlashBinaryName) < 0) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        var result: MutableList<String>? = null
        var i = lo
        while (i < typeIdsSize) {
            val afterDollar = matchInnerPrefixEndOffset(i, parentSlashBinaryName)
            if (afterDollar < 0) break
            if (typeToClassDef[i] >= 0 && isDirectInnerTail(afterDollar)) {
                val descriptor = typeDescriptor(i)
                if (descriptor != null) {
                    if (result == null) result = mutableListOf()
                    result.add(descriptorToBinaryName(descriptor))
                }
            }
            i++
        }
        return result ?: emptyList()
    }

    /**
     * Returns the `class_defs` index for an unambiguous bare simple alias, [NOT_FOUND] (`-1`)
     * when absent, or [AMBIGUOUS_CLASS_DEF] (`-2`) when multiple classes share [simple].
     */
    fun findClassDefBySimpleAlias(simple: String): Int {
        if (simple.isEmpty()) return NOT_FOUND
        return simpleAliasIndex[simple] ?: NOT_FOUND
    }

    /**
     * Returns the decoded [DexClass] for an unambiguous bare simple alias, or null when
     * absent or ambiguous.
     */
    fun classForSimpleAlias(simple: String): DexClass? {
        val idx = findClassDefBySimpleAlias(simple)
        return if (idx >= 0) decodeClass(idx) else null
    }

    /**
     * Returns the binary name of every valid `class_def` in dex order without decoding
     * fields, methods, or prototypes.
     */
    fun classBinaryNames(): List<String> {
        if (classDefsSize == 0) return emptyList()
        val result = ArrayList<String>(classDefsSize)
        for (i in 0 until classDefsSize) {
            val classIdx = readU4(bytes, classDefsOff + i * CLASS_DEF_ITEM_SIZE)
            val descriptor = typeDescriptor(classIdx) ?: continue
            result.add(descriptorToBinaryName(descriptor))
        }
        return result
    }

    /**
     * Returns the binary name of a single `class_def` without decoding its fields/methods.
     */
    fun classBinaryNameAt(classDefIdx: Int): String? {
        if (classDefIdx !in 0 until classDefsSize) return null
        val classIdx = readU4(bytes, classDefsOff + classDefIdx * CLASS_DEF_ITEM_SIZE)
        return typeDescriptor(classIdx)?.let(::descriptorToBinaryName)
    }

    /**
     * Decodes every valid `class_def` in dex order. Produces the exact same [DexClass]
     * sequence as [parseDex].
     */
    fun decodeAllClasses(): List<DexClass> {
        if (classDefsSize == 0) return emptyList()
        val result = ArrayList<DexClass>(classDefsSize)
        for (i in 0 until classDefsSize) {
            decodeClass(i)?.let(result::add)
        }
        return result
    }

    /**
     * On-demand decoding of a single `class_def_item`, memoized lock-free.
     */
    fun decodeClass(classDefIdx: Int): DexClass? {
        if (classDefIdx !in 0 until classDefsSize) return null
        val cached = classCache[classDefIdx]
        if (cached != null) {
            return if (cached === INVALID_SENTINEL) null else cached as DexClass
        }
        val decoded = decodeClassUncached(classDefIdx)
        classCache[classDefIdx] = decoded ?: INVALID_SENTINEL
        return decoded
    }

    internal fun decodedStringCount(): Int {
        var count = 0
        for (entry in stringCache) {
            if (entry != null) count++
        }
        return count
    }

    internal fun decodedClassCount(): Int {
        var count = 0
        for (entry in classCache) {
            if (entry != null) count++
        }
        return count
    }

    private fun decodeClassUncached(classDefIdx: Int): DexClass? {
        val off = classDefsOff + classDefIdx * CLASS_DEF_ITEM_SIZE
        if (off < 0 || off + CLASS_DEF_ITEM_SIZE > bytes.size) return null
        val classIdx = readU4(bytes, off)
        val accessFlags = readU4(bytes, off + 4)
        val superclassIdx = readU4(bytes, off + 8)
        val interfacesOff = readU4(bytes, off + 12)
        val classDataOff = readU4(bytes, off + 24)

        val descriptor = typeDescriptor(classIdx) ?: return null
        val binaryName = descriptorToBinaryName(descriptor)
        val superbinaryName =
            if (superclassIdx == NO_INDEX) null
            else typeDescriptor(superclassIdx)?.let(::descriptorToBinaryName)
        val interfaces =
            if (interfacesOff == 0) emptyList()
            else readTypeListBinaryNames(interfacesOff)

        if (classDataOff == 0) {
            return DexClass(
                binaryName = binaryName,
                simpleName = binaryName.substringAfterLast('/'),
                accessFlags = accessFlags,
                superbinaryName = superbinaryName,
                interfaceBinaryNames = interfaces,
                fields = emptyList(),
                methods = emptyList()
            )
        }

        val reader = DexByteReader(bytes)
        reader.seek(classDataOff)
        val staticFieldCount = reader.readUleb128()
        val instanceFieldCount = reader.readUleb128()
        val directMethodCount = reader.readUleb128()
        val virtualMethodCount = reader.readUleb128()
        if (reader.failed) return null

        val totalFields = staticFieldCount + instanceFieldCount
        val fields = if (totalFields > 0) ArrayList<DexField>(totalFields) else emptyList()
        var fieldIndex = 0
        for (i in 0 until totalFields) {
            if (i == staticFieldCount) fieldIndex = 0
            val idxDiff = reader.readUleb128()
            val fieldFlags = reader.readUleb128()
            if (reader.failed) return null
            fieldIndex += idxDiff
            decodeField(fieldIndex, fieldFlags)?.let { (fields as ArrayList<DexField>).add(it) }
        }

        val totalMethods = directMethodCount + virtualMethodCount
        val methods = if (totalMethods > 0) ArrayList<DexMethod>(totalMethods) else emptyList()
        var methodIndex = 0
        for (i in 0 until totalMethods) {
            if (i == directMethodCount) methodIndex = 0
            val idxDiff = reader.readUleb128()
            val methodFlags = reader.readUleb128()
            reader.readUleb128() // code_off: consumed, never followed
            if (reader.failed) return null
            methodIndex += idxDiff
            decodeMethod(methodIndex, methodFlags)?.let { (methods as ArrayList<DexMethod>).add(it) }
        }

        return DexClass(
            binaryName = binaryName,
            simpleName = binaryName.substringAfterLast('/'),
            accessFlags = accessFlags,
            superbinaryName = superbinaryName,
            interfaceBinaryNames = interfaces,
            fields = fields,
            methods = methods
        )
    }

    private fun decodeField(fieldIdx: Int, accessFlags: Int): DexField? {
        if (fieldIdx !in 0 until fieldIdsSize) return null
        val off = fieldIdsOff + fieldIdx * FIELD_ID_ITEM_SIZE
        val typeIdx = readU2(bytes, off + 2)
        val nameIdx = readU4(bytes, off + 4)
        val typeDesc = typeDescriptor(typeIdx) ?: return null
        val name = stringAt(nameIdx) ?: return null
        return DexField(name = name, typeDescriptor = typeDesc, accessFlags = accessFlags)
    }

    private fun decodeMethod(methodIdx: Int, accessFlags: Int): DexMethod? {
        if (methodIdx !in 0 until methodIdsSize) return null
        val off = methodIdsOff + methodIdx * METHOD_ID_ITEM_SIZE
        val protoIdx = readU2(bytes, off + 2)
        val nameIdx = readU4(bytes, off + 4)
        val name = stringAt(nameIdx) ?: return null
        val proto = protoAt(protoIdx) ?: return null
        return DexMethod(
            name = name,
            parameterDescriptors = proto.parameterDescriptors,
            returnDescriptor = proto.returnDescriptor,
            accessFlags = accessFlags
        )
    }

    private fun protoAt(protoIdx: Int): ProtoInfo? {
        if (protoIdx !in 0 until protoIdsSize) return null
        val cached = protoCache[protoIdx]
        if (cached != null) {
            return if (cached === INVALID_SENTINEL) null else cached as ProtoInfo
        }
        val off = protoIdsOff + protoIdx * PROTO_ID_ITEM_SIZE
        val returnTypeIdx = readU4(bytes, off + 4)
        val parametersOff = readU4(bytes, off + 8)
        val returnDescriptor = typeDescriptor(returnTypeIdx)
        val proto = if (returnDescriptor == null) {
            null
        } else {
            val params = if (parametersOff == 0) emptyList() else readTypeListDescriptors(parametersOff)
            ProtoInfo(returnDescriptor, params)
        }
        protoCache[protoIdx] = proto ?: INVALID_SENTINEL
        return proto
    }

    private fun readTypeListDescriptors(offset: Int): List<String> {
        if (offset < 0 || offset > bytes.size - 4) return emptyList()
        val size = readU4(bytes, offset)
        if (size <= 0 || offset.toLong() + 4L + size.toLong() * 2L > bytes.size) return emptyList()
        val result = ArrayList<String>(size)
        var pos = offset + 4
        for (i in 0 until size) {
            val typeIdx = readU2(bytes, pos)
            pos += 2
            typeDescriptor(typeIdx)?.let(result::add)
        }
        return result
    }

    private fun readTypeListBinaryNames(offset: Int): List<String> {
        if (offset < 0 || offset > bytes.size - 4) return emptyList()
        val size = readU4(bytes, offset)
        if (size <= 0 || offset.toLong() + 4L + size.toLong() * 2L > bytes.size) return emptyList()
        val result = ArrayList<String>(size)
        var pos = offset + 4
        for (i in 0 until size) {
            val typeIdx = readU2(bytes, pos)
            pos += 2
            typeDescriptor(typeIdx)?.let { result.add(descriptorToBinaryName(it)) }
        }
        return result
    }

    private fun typeDescriptor(typeIdx: Int): String? {
        if (typeIdx !in 0 until typeIdsSize) return null
        val cached = typeCache[typeIdx]
        if (cached != null) {
            return if (cached === INVALID_SENTINEL) null else cached as String
        }
        val strIdx = readU4(bytes, typeIdsOff + typeIdx * TYPE_ID_ITEM_SIZE)
        val decoded = stringAt(strIdx)
        typeCache[typeIdx] = decoded ?: INVALID_SENTINEL
        return decoded
    }

    private fun stringAt(stringIdx: Int): String? {
        if (stringIdx !in 0 until stringIdsSize) return null
        val cached = stringCache[stringIdx]
        if (cached != null) {
            return if (cached === INVALID_SENTINEL) null else cached as String
        }
        val dataOffset = readU4(bytes, stringIdsOff + stringIdx * STRING_ID_ITEM_SIZE)
        val decoded = if (dataOffset !in 0 until bytes.size) {
            null
        } else {
            val reader = DexByteReader(bytes)
            reader.seek(dataOffset)
            val utf16Size = reader.readUleb128()
            if (reader.failed) null else reader.readMutf8(utf16Size)
        }
        stringCache[stringIdx] = decoded ?: INVALID_SENTINEL
        return decoded
    }

    /**
     * Returns the byte offset of the first MUTF-8 byte of `type_ids[typeIdx]`, or `-1` on invalid bounds.
     */
    private fun typeDescriptorMutf8Start(typeIdx: Int): Int {
        val strIdx = readU4(bytes, typeIdsOff + typeIdx * TYPE_ID_ITEM_SIZE)
        if (strIdx !in 0 until stringIdsSize) return -1
        val dataOff = readU4(bytes, stringIdsOff + strIdx * STRING_ID_ITEM_SIZE)
        if (dataOff !in 0 until bytes.size) return -1
        return skipUleb128(bytes, dataOff)
    }

    /**
     * Zero-allocation comparison between raw MUTF-8 descriptor at `type_ids[typeIdx]`
     * and the target `'L' + slashBinaryName + ';'`.
     */
    private fun compareTypeDescriptorToClass(typeIdx: Int, slashBinaryName: String): Int {
        var p = typeDescriptorMutf8Start(typeIdx)
        if (p < 0) return -1
        val size = bytes.size
        val b0 = if (p < size) bytes[p].toInt() and 0xFF else 0
        if (b0 != 'L'.code) return b0 - 'L'.code
        p++
        val len = slashBinaryName.length
        for (i in 0 until len) {
            val b = if (p < size) bytes[p].toInt() and 0xFF else 0
            val c = slashBinaryName[i].code
            if (b != c) return b - c
            p++
        }
        val bSemi = if (p < size) bytes[p].toInt() and 0xFF else 0
        if (bSemi != ';'.code) return bSemi - ';'.code
        p++
        return if (p < size) bytes[p].toInt() and 0xFF else 0
    }

    /**
     * Zero-allocation prefix comparison for lower-bound search of `'L' + parentSlashBinaryName + '$'`.
     * Returns `0` when the descriptor starts with that prefix, `< 0` when strictly before, `> 0` when after.
     */
    private fun compareTypeDescriptorToInnerPrefix(typeIdx: Int, parentSlashBinaryName: String): Int {
        var p = typeDescriptorMutf8Start(typeIdx)
        if (p < 0) return -1
        val size = bytes.size
        val b0 = if (p < size) bytes[p].toInt() and 0xFF else 0
        if (b0 != 'L'.code) return b0 - 'L'.code
        p++
        val len = parentSlashBinaryName.length
        for (i in 0 until len) {
            val b = if (p < size) bytes[p].toInt() and 0xFF else 0
            val c = parentSlashBinaryName[i].code
            if (b != c) return b - c
            p++
        }
        val bDollar = if (p < size) bytes[p].toInt() and 0xFF else 0
        return bDollar - '$'.code
    }

    /**
     * If `type_ids[typeIdx]` starts with `'L' + parentSlashBinaryName + '$'`, returns the byte
     * offset immediately following that `'$'`; otherwise returns `-1`.
     */
    private fun matchInnerPrefixEndOffset(typeIdx: Int, parentSlashBinaryName: String): Int {
        var p = typeDescriptorMutf8Start(typeIdx)
        if (p < 0) return -1
        val size = bytes.size
        if (p >= size || (bytes[p].toInt() and 0xFF) != 'L'.code) return -1
        p++
        val len = parentSlashBinaryName.length
        if (p + len >= size) return -1
        for (i in 0 until len) {
            if ((bytes[p + i].toInt() and 0xFF) != parentSlashBinaryName[i].code) return -1
        }
        p += len
        if (p >= size || (bytes[p].toInt() and 0xFF) != '$'.code) return -1
        return p + 1
    }

    /**
     * Checks that the descriptor tail starting at [tailStart] (right after `'$'`) has no
     * further `'$'` and ends with `';'` followed by NUL (`0x00`).
     */
    private fun isDirectInnerTail(tailStart: Int): Boolean {
        var p = tailStart
        val size = bytes.size
        var prev = 0
        var length = 0
        while (p < size) {
            val b = bytes[p].toInt() and 0xFF
            if (b == 0) {
                return length >= 2 && prev == ';'.code
            }
            if (b == '$'.code) return false
            prev = b
            length++
            p++
        }
        return false
    }

    private fun buildSimpleAliasIndex(): Map<String, Int> {
        if (classDefsSize == 0) return emptyMap()
        val map = HashMap<String, Int>(classDefsSize * 4 / 3 + 1)
        for (classDefIdx in 0 until classDefsSize) {
            val classIdx = readU4(bytes, classDefsOff + classDefIdx * CLASS_DEF_ITEM_SIZE)
            if (classIdx !in 0 until typeIdsSize || typeToClassDef[classIdx] != classDefIdx) continue
            val alias = extractSimpleAlias(classIdx) ?: continue
            if (alias.isEmpty()) continue
            val existing = map[alias]
            if (existing == null) {
                map[alias] = classDefIdx
            } else if (existing != AMBIGUOUS_CLASS_DEF) {
                map[alias] = AMBIGUOUS_CLASS_DEF
            }
        }
        return map
    }

    /**
     * Extracts the simple alias (after last `/` or `$`, excluding trailing `;`) directly from
     * raw ASCII descriptor bytes without decoding the full descriptor string. Falls back to
     * [typeDescriptor] on non-ASCII bytes.
     */
    private fun extractSimpleAlias(typeIdx: Int): String? {
        val start = typeDescriptorMutf8Start(typeIdx)
        if (start < 0 || start >= bytes.size) return null
        val size = bytes.size
        var p = start
        var lastSep = start - 1
        var ascii = true
        while (p < size) {
            val b = bytes[p].toInt() and 0xFF
            if (b == 0) break
            if (b >= 0x80) {
                ascii = false
                break
            }
            if (b == '/'.code || b == '$'.code) {
                lastSep = p
            }
            p++
        }
        if (!ascii) {
            val desc = typeDescriptor(typeIdx) ?: return null
            val bin = descriptorToBinaryName(desc)
            return bin.substringAfterLast('/').substringAfterLast('$')
        }
        if (p >= size) return null
        val isLDescriptor = (p - start >= 2) &&
            (bytes[start].toInt() and 0xFF) == 'L'.code &&
            (bytes[p - 1].toInt() and 0xFF) == ';'.code
        val contentStart = if (isLDescriptor) start + 1 else start
        val contentEnd = if (isLDescriptor) p - 1 else p
        val aliasStart = if (lastSep >= contentStart) lastSep + 1 else contentStart
        if (aliasStart >= contentEnd) return ""
        return bytes.decodeToString(aliasStart, contentEnd)
    }

    companion object {
        const val NOT_FOUND = -1
        const val AMBIGUOUS_CLASS_DEF = -2

        private const val HEADER_SIZE = 0x70
        private const val ENDIAN_TAG_LITTLE = 0x12345678
        private const val NO_INDEX = -1
        private const val STRING_ID_ITEM_SIZE = 4
        private const val TYPE_ID_ITEM_SIZE = 4
        private const val PROTO_ID_ITEM_SIZE = 12
        private const val FIELD_ID_ITEM_SIZE = 8
        private const val METHOD_ID_ITEM_SIZE = 8
        private const val CLASS_DEF_ITEM_SIZE = 32

        private val INVALID_SENTINEL = Any()

        /**
         * Opens [bytes] as a lazy random-access [DexFile] in O(T + C) integer time without
         * decoding any strings. Returns `null` when the header, magic, or endian tag is invalid.
         */
        fun open(bytes: ByteArray): DexFile? {
            if (bytes.size < HEADER_SIZE || !hasDexMagic(bytes)) return null
            if (readU4(bytes, 0x28) != ENDIAN_TAG_LITTLE) return null

            val rawStringIdsSize = readU4(bytes, 0x38)
            val stringIdsOff = readU4(bytes, 0x3C)
            val rawTypeIdsSize = readU4(bytes, 0x40)
            val typeIdsOff = readU4(bytes, 0x44)
            val rawProtoIdsSize = readU4(bytes, 0x48)
            val protoIdsOff = readU4(bytes, 0x4C)
            val rawFieldIdsSize = readU4(bytes, 0x50)
            val fieldIdsOff = readU4(bytes, 0x54)
            val rawMethodIdsSize = readU4(bytes, 0x58)
            val methodIdsOff = readU4(bytes, 0x5C)
            val rawClassDefsSize = readU4(bytes, 0x60)
            val classDefsOff = readU4(bytes, 0x64)

            val stringIdsSize = if (sectionFits(bytes.size, rawStringIdsSize, stringIdsOff, STRING_ID_ITEM_SIZE)) rawStringIdsSize else 0
            val typeIdsSize = if (sectionFits(bytes.size, rawTypeIdsSize, typeIdsOff, TYPE_ID_ITEM_SIZE)) rawTypeIdsSize else 0
            val protoIdsSize = if (sectionFits(bytes.size, rawProtoIdsSize, protoIdsOff, PROTO_ID_ITEM_SIZE)) rawProtoIdsSize else 0
            val fieldIdsSize = if (sectionFits(bytes.size, rawFieldIdsSize, fieldIdsOff, FIELD_ID_ITEM_SIZE)) rawFieldIdsSize else 0
            val methodIdsSize = if (sectionFits(bytes.size, rawMethodIdsSize, methodIdsOff, METHOD_ID_ITEM_SIZE)) rawMethodIdsSize else 0
            val classDefsSize = if (sectionFits(bytes.size, rawClassDefsSize, classDefsOff, CLASS_DEF_ITEM_SIZE)) rawClassDefsSize else 0

            val typeToClassDef = IntArray(typeIdsSize) { NOT_FOUND }
            var validClassCount = 0
            for (i in 0 until classDefsSize) {
                val classIdx = readU4(bytes, classDefsOff + i * CLASS_DEF_ITEM_SIZE)
                if (classIdx in 0 until typeIdsSize && typeToClassDef[classIdx] == NOT_FOUND) {
                    typeToClassDef[classIdx] = i
                    validClassCount++
                }
            }

            // Verify that type_ids descriptors are strictly sorted in raw unsigned byte order.
            // Checking raw bytes (no String allocation) catches both unsorted type_ids and
            // synthetic test DEX files whose string_ids are not lexicographically sorted.
            val typeIdsSorted = verifyTypeIdsSorted(bytes, typeIdsSize, typeIdsOff, stringIdsSize, stringIdsOff)

            return DexFile(
                bytes = bytes,
                stringIdsSize = stringIdsSize,
                stringIdsOff = stringIdsOff,
                typeIdsSize = typeIdsSize,
                typeIdsOff = typeIdsOff,
                protoIdsSize = protoIdsSize,
                protoIdsOff = protoIdsOff,
                fieldIdsSize = fieldIdsSize,
                fieldIdsOff = fieldIdsOff,
                methodIdsSize = methodIdsSize,
                methodIdsOff = methodIdsOff,
                classDefsSize = classDefsSize,
                classDefsOff = classDefsOff,
                typeToClassDef = typeToClassDef,
                isTypeIdsSorted = typeIdsSorted,
                classCount = validClassCount
            )
        }

        private fun hasDexMagic(bytes: ByteArray): Boolean {
            if (bytes.size < 8) return false
            val version = bytes[6].toInt() and 0xFF
            return bytes[0] == 0x64.toByte() &&
                bytes[1] == 0x65.toByte() &&
                bytes[2] == 0x78.toByte() &&
                bytes[3] == 0x0A.toByte() &&
                bytes[4] == 0x30.toByte() &&
                bytes[5] == 0x33.toByte() &&
                (version == 0x35 || version == 0x37 || version == 0x38 || version == 0x39) &&
                bytes[7] == 0x00.toByte()
        }

        private fun sectionFits(fileSize: Int, size: Int, offset: Int, entrySize: Int): Boolean {
            if (size < 0 || offset < 0) return false
            return offset.toLong() + size.toLong() * entrySize.toLong() <= fileSize.toLong()
        }

        private fun readU2(bytes: ByteArray, offset: Int): Int {
            return (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8)
        }

        private fun readU4(bytes: ByteArray, offset: Int): Int {
            return (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)
        }

        private fun skipUleb128(bytes: ByteArray, offset: Int): Int {
            var p = offset
            val limit = minOf(offset + 5, bytes.size)
            while (p < limit) {
                if ((bytes[p++].toInt() and 0x80) == 0) return p
            }
            return -1
        }

        private fun verifyTypeIdsSorted(
            bytes: ByteArray,
            typeIdsSize: Int,
            typeIdsOff: Int,
            stringIdsSize: Int,
            stringIdsOff: Int
        ): Boolean {
            if (typeIdsSize <= 1) return true
            if (stringIdsSize == 0) return false
            var prevDescIdx = -1
            var prevMutf8Start = -1
            for (i in 0 until typeIdsSize) {
                val descIdx = readU4(bytes, typeIdsOff + i * TYPE_ID_ITEM_SIZE)
                if (descIdx !in 0 until stringIdsSize) return false
                if (i > 0 && descIdx <= prevDescIdx) return false
                val dataOff = readU4(bytes, stringIdsOff + descIdx * STRING_ID_ITEM_SIZE)
                if (dataOff !in 0 until bytes.size) return false
                val mutf8Start = skipUleb128(bytes, dataOff)
                if (mutf8Start < 0 || mutf8Start >= bytes.size) return false
                if (prevMutf8Start >= 0) {
                    if (compareRawNulTerminated(bytes, prevMutf8Start, mutf8Start) >= 0) {
                        return false
                    }
                }
                prevDescIdx = descIdx
                prevMutf8Start = mutf8Start
            }
            return true
        }

        /**
         * Compares two NUL-terminated raw byte spans in unsigned byte order.
         * Returns `>= 0` if non-ASCII bytes are encountered in the compared prefix so
         * callers safely fall back to decoded lookups.
         */
        private fun compareRawNulTerminated(bytes: ByteArray, offA: Int, offB: Int): Int {
            var pa = offA
            var pb = offB
            val size = bytes.size
            while (pa < size && pb < size) {
                val a = bytes[pa].toInt() and 0xFF
                val b = bytes[pb].toInt() and 0xFF
                if (a >= 0x80 || b >= 0x80) return 1 // bail to safe fallback on non-ASCII
                if (a != b) return a - b
                if (a == 0) return 0
                pa++
                pb++
            }
            return 1
        }

        private fun isAscii(value: String): Boolean {
            for (i in 0 until value.length) {
                if (value[i].code >= 0x80) return false
            }
            return true
        }
    }
}
