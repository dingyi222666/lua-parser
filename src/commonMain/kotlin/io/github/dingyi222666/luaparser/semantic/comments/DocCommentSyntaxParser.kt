package io.github.dingyi222666.luaparser.semantic.comments

import io.github.dingyi222666.luaparser.parser.ast.node.CommentStatement
import io.github.dingyi222666.luaparser.parser.ast.node.Position
import io.github.dingyi222666.luaparser.parser.ast.node.Range
import io.github.dingyi222666.luaparser.semantic.types.syntax.indexOfTopLevelChar
import io.github.dingyi222666.luaparser.semantic.types.syntax.splitTopLevelToken
import io.github.dingyi222666.luaparser.semantic.types.syntax.splitTopLevelTypeText
import io.github.dingyi222666.luaparser.semantic.types.syntax.TypeSyntaxParser

internal data class ParsedDocComment(
    val syntax: DocCommentSyntax?,
    val inlineTypeText: String?
)

class DocCommentSyntaxParser {

    private companion object {
        /** Longest-first candidate attempts in [recoverOperatorDelimitedTypePrefix]. */
        const val RECOVERY_CANDIDATE_LIMIT = 8
        val VISIBILITY_MODIFIERS = setOf("public", "private", "protected", "package")
    }

    fun parse(comments: List<CommentStatement>): DocCommentSyntax? = parseWithInlineType(comments).syntax

    internal fun parseWithInlineType(comments: List<CommentStatement>): ParsedDocComment {
        if (comments.isEmpty()) {
            return ParsedDocComment(null, null)
        }

        val description = mutableListOf<String>()
        val tags = mutableListOf<DocTagSyntax>()
        var currentTagIndex = -1
        var inlineTypeText: String? = null

        comments.forEach { comment ->
            comment.comment.lines().forEachIndexed { index, rawLine ->
                val trimmedRaw = rawLine.trim()
                // Skip LuaLS preprocessor directives (e.g. `---#if VERSION >= 5.2`, `---#else`, `---#end`)
                // so they neither break multi-line `---|` union blocks nor pollute tag descriptions.
                if (trimmedRaw.startsWith("---#")) {
                    return@forEachIndexed
                }
                val line = normalizeCommentLine(trimmedRaw)
                val lineInfo = DocLineInfo(
                    sourceLine = comment.range.start.line + index,
                    rawLine = rawLine,
                    normalizedLine = line
                )
                if (line.startsWith("@")) {
                    parseTag(lineInfo)?.let {
                        tags.add(it)
                        currentTagIndex = tags.lastIndex
                        if (it is TypeTagSyntax &&
                            lineInfo.normalizedLine.removePrefix("@type").trim().isNotBlank()
                        ) inlineTypeText = it.typeText
                    }
                } else if (line.startsWith("|") && currentTagIndex >= 0) {
                    val updated = appendUnionArm(tags[currentTagIndex], line)
                    tags[currentTagIndex] = updated
                    if (updated is TypeTagSyntax) {
                        inlineTypeText = updated.typeText
                    }
                } else if (line.isNotBlank()) {
                    if (currentTagIndex >= 0) {
                        tags[currentTagIndex] = appendDescription(tags[currentTagIndex], line)
                    } else {
                        description.add(line)
                    }
                }
            }
        }

        return ParsedDocComment(
            syntax = DocCommentSyntax(
                description = description.joinToString("\n").trim(),
                tags = tags
            ),
            inlineTypeText = inlineTypeText
        )
    }

    fun findInlineTypeText(comments: List<CommentStatement>): String? =
        parseWithInlineType(comments).inlineTypeText

    private fun parseTag(lineInfo: DocLineInfo): DocTagSyntax? {
        val line = lineInfo.normalizedLine
        val body = line.removePrefix("@").trim()
        if (body.isEmpty()) {
            return null
        }

        val rawTagName = body.takeWhile { !it.isWhitespace() }
        val content = body.drop(rawTagName.length).trim()
        // Handle `@class(exact) Foo` where attributes are attached directly to the tag name.
        val parenIdx = rawTagName.indexOf('(')
        val (tagName, attachedAttrs) = if (parenIdx > 0 && rawTagName.endsWith(")") && rawTagName.substring(0, parenIdx) == "class") {
            "class" to rawTagName.substring(parenIdx)
        } else {
            rawTagName to null
        }
        return runCatching {
            when (tagName) {
                "type" -> parseTypeTag(content, lineInfo)
                "param" -> parseParamTag(content, lineInfo)
                "return" -> parseReturnTag(content, lineInfo)
                "class" -> parseClassTag(if (attachedAttrs != null) "$attachedAttrs $content".trim() else content, lineInfo)
                "java-class" -> parseJavaClassTag(content, lineInfo)
                "field" -> parseFieldTag(content, lineInfo)
                "generic" -> parseGenericTag(content, lineInfo)
                "alias" -> parseAliasTag(content, lineInfo)
                "overload" -> OverloadTagSyntax(signatureText = content, range = lineRange(lineInfo))
                "method" -> parseMethodTag(content, lineInfo)
                "cast" -> parseCastTag(content, lineInfo)
                "vararg" -> parseVarargTag(content, lineInfo)
                else -> UnknownTagSyntax(tagName = tagName, content = content, range = lineRange(lineInfo))
            }
        }.getOrElse {
            UnknownTagSyntax(tagName = tagName, content = content, range = lineRange(lineInfo))
        }
    }

    private fun parseTypeTag(content: String, lineInfo: DocLineInfo): TypeTagSyntax {
        val parsedType = parseMultiTypePrefix(content)
        return TypeTagSyntax(
            typeText = parsedType?.typeText ?: content.ifBlank { "any" },
            description = parsedType?.description.orEmpty(),
            range = lineRange(lineInfo)
        )
    }

    private fun parseParamTag(content: String, lineInfo: DocLineInfo): ParamTagSyntax {
        val (_, afterAttrs) = stripLeadingParenAttributes(content.trim())
        val (nameToken, remainder) = splitTopLevelToken(afterAttrs)
        if (nameToken == "...") {
            val parsedType = parseTypePrefix(remainder)
            return ParamTagSyntax(
                name = "...",
                typeText = parsedType?.typeText,
                optional = false,
                vararg = true,
                description = fallbackDescription(parsedType, remainder),
                range = tokenRange(lineInfo, "...")
            )
        }
        // Variadic generic parameter pack: `---@param ...F` or `---@param (readonly) ...T any`
        if (nameToken.startsWith("...") && nameToken.length > 3) {
            val packName = nameToken.removePrefix("...").removeSuffix("?")
            val parsedType = parseTypePrefix(remainder)
            return ParamTagSyntax(
                name = "...",
                typeText = parsedType?.typeText ?: packName.ifBlank { null },
                optional = false,
                vararg = true,
                description = fallbackDescription(parsedType, remainder),
                range = tokenRange(lineInfo, nameToken)
            )
        }
        val optional = nameToken.endsWith("?")
        val parsedType = parseTypePrefix(remainder)
        return ParamTagSyntax(
            name = nameToken.removeSuffix("?"),
            typeText = parsedType?.typeText,
            optional = optional,
            vararg = false,
            description = fallbackDescription(parsedType, remainder),
            range = tokenRange(lineInfo, nameToken.removeSuffix("?"))
        )
    }

    private fun parseReturnTag(content: String, lineInfo: DocLineInfo): ReturnTagSyntax {
        val parts = splitTopLevelTypeText(content, ',')
        if (parts.isEmpty()) {
            return ReturnTagSyntax(range = lineRange(lineInfo))
        }

        val typeTexts = mutableListOf<String>()
        var description = ""
        parts.forEachIndexed { index, part ->
            val trimmedPart = part.trim()
            val parsedType = parseReturnPartType(trimmedPart)
            when {
                parsedType != null -> {
                    typeTexts.add(parsedType.typeText)
                    if (index == parts.lastIndex && parsedType.description.isNotBlank()) {
                        description = parsedType.description
                    }
                }

                trimmedPart.isNotEmpty() && index == parts.lastIndex && typeTexts.isNotEmpty() -> {
                    description = trimmedPart
                }

                trimmedPart.isNotEmpty() -> typeTexts.add(trimmedPart)
            }
        }

        return ReturnTagSyntax(typeTexts = typeTexts, description = description, range = lineRange(lineInfo))
    }

    /**
     * Parses one comma-separated `@return` slot, normalizing LuaLS prefix variadic return
     * forms (`...`, `...: any`, `... any`, `...Lua.FileReturns<T>`, `...([K, V] | [nil])`)
     * into canonical postfix vararg syntax (`T...`).
     */
    private fun parseReturnPartType(part: String): ParsedTypeText? {
        if (!part.startsWith("...")) {
            return parseTypePrefix(part)
        }
        val afterEllipsis = part.removePrefix("...").trimStart().let {
            if (it.startsWith(":")) it.drop(1).trimStart() else it
        }
        if (afterEllipsis.isEmpty() || afterEllipsis.startsWith("#") || afterEllipsis.startsWith("--")) {
            return ParsedTypeText(typeText = "any...", description = afterEllipsis)
        }
        val inner = parseTypePrefix(afterEllipsis) ?: return ParsedTypeText(typeText = "any...", description = afterEllipsis)
        val wrapped = if (inner.typeText.contains('|') || inner.typeText.contains('&') || inner.typeText.contains(',')) {
            if (inner.typeText.startsWith("(") && inner.typeText.endsWith(")")) {
                "${inner.typeText}..."
            } else {
                "(${inner.typeText})..."
            }
        } else {
            "${inner.typeText}..."
        }
        return ParsedTypeText(typeText = wrapped, description = inner.description)
    }

    private fun parseClassTag(content: String, lineInfo: DocLineInfo): ClassTagSyntax {
        val (attributes, body) = stripLeadingParenAttributes(content.trim())
        val colonIndex = indexOfTopLevelChar(body, ':')
        val (name, declaredTypeParameters) = parseNamedTypeHeader(
            if (colonIndex == -1) body else body.substring(0, colonIndex).trim()
        )
        return ClassTagSyntax(
            name = name,
            parentName = colonIndex.takeIf { it != -1 }
                ?.let { body.substring(it + 1).trim().ifBlank { null } },
            declaredTypeParameters = declaredTypeParameters,
            attributes = attributes,
            range = tokenRange(lineInfo, name)
        )
    }

    private fun parseJavaClassTag(content: String, lineInfo: DocLineInfo): JavaClassTagSyntax {
        val (className, description) = splitTopLevelToken(content.trim())
        return JavaClassTagSyntax(
            className = className,
            description = description,
            range = tokenRange(lineInfo, className)
        )
    }

    private fun parseFieldTag(content: String, lineInfo: DocLineInfo): FieldTagSyntax {
        val (visibility, afterVisibility) = extractVisibilityModifier(content)
        val (_, afterAttrs) = stripLeadingParenAttributes(afterVisibility.trim())
        val (nameToken, remainder) = splitTopLevelToken(afterAttrs)
        val parsedType = parseTypePrefix(remainder)
        val optional = nameToken.endsWith("?")
        val baseToken = nameToken.removeSuffix("?")
        if (baseToken.startsWith("[") && baseToken.endsWith("]") && baseToken.length >= 2) {
            val inner = baseToken.substring(1, baseToken.length - 1).trim()
            val isQuoted = (inner.startsWith("\"") && inner.endsWith("\"") && inner.length >= 2) ||
                (inner.startsWith("'") && inner.endsWith("'") && inner.length >= 2)
            if (isQuoted) {
                val unquotedName = inner.substring(1, inner.length - 1)
                return FieldTagSyntax(
                    name = unquotedName,
                    typeText = parsedType?.typeText,
                    optional = optional,
                    visibility = visibility,
                    description = fallbackDescription(parsedType, remainder),
                    range = tokenRange(lineInfo, baseToken)
                )
            }
            return FieldTagSyntax(
                name = baseToken,
                typeText = parsedType?.typeText,
                optional = optional,
                visibility = visibility,
                isIndexed = true,
                keyTypeText = inner.ifBlank { null },
                description = fallbackDescription(parsedType, remainder),
                range = tokenRange(lineInfo, baseToken)
            )
        }
        return FieldTagSyntax(
            name = baseToken,
            typeText = parsedType?.typeText,
            optional = optional,
            visibility = visibility,
            description = fallbackDescription(parsedType, remainder),
            range = tokenRange(lineInfo, baseToken)
        )
    }

    private fun parseCastTag(content: String, lineInfo: DocLineInfo): CastTagSyntax {
        val (targetName, remainder) = splitTopLevelToken(content.trim())
        val trimmedRem = remainder.trim()
        val (mode, typeSource) = when {
            trimmedRem.startsWith("+") -> CastMode.ADD to trimmedRem.drop(1).trim()
            trimmedRem.startsWith("-") -> CastMode.REMOVE to trimmedRem.drop(1).trim()
            else -> CastMode.REPLACE to trimmedRem
        }
        val parsedType = if (typeSource == "?") {
            ParsedTypeText(typeText = "nil", description = "")
        } else {
            parseTypePrefix(typeSource)
        }
        return CastTagSyntax(
            targetName = targetName,
            typeText = parsedType?.typeText,
            mode = mode,
            description = fallbackDescription(parsedType, typeSource),
            range = tokenRange(lineInfo, targetName)
        )
    }

    private fun parseVarargTag(content: String, lineInfo: DocLineInfo): VarargTagSyntax {
        val parsedType = parseTypePrefix(content)
        return VarargTagSyntax(
            typeText = parsedType?.typeText,
            description = fallbackDescription(parsedType, content),
            range = lineRange(lineInfo)
        )
    }

    private fun parseGenericTag(content: String, lineInfo: DocLineInfo): GenericTagSyntax {
        val parameters = splitTolerantGenericParameters(content).mapNotNull { part ->
            val trimmed = part.trim()
            if (trimmed.isEmpty()) {
                return@mapNotNull null
            }

            val eqIndex = indexOfTopLevelChar(trimmed, '=')
            val beforeEq = if (eqIndex == -1) trimmed else trimmed.substring(0, eqIndex).trim()
            val defaultTypeText = if (eqIndex == -1) null else trimmed.substring(eqIndex + 1).trim().ifBlank { null }

            val colonIndex = indexOfTopLevelChar(beforeEq, ':')
            val rawName = if (colonIndex == -1) beforeEq else beforeEq.substring(0, colonIndex).trim()
            val vararg = rawName.startsWith("...")
            val name = if (vararg) rawName.removePrefix("...").trim() else rawName
            val constraintText = if (colonIndex == -1) null else beforeEq.substring(colonIndex + 1).trim().ifBlank { null }

            GenericParameterSyntax(
                name = name,
                constraintText = constraintText,
                defaultTypeText = defaultTypeText,
                vararg = vararg,
                range = tokenRange(lineInfo, name)
            )
        }

        return GenericTagSyntax(parameters = parameters, range = lineRange(lineInfo))
    }

    private fun splitTolerantGenericParameters(text: String): List<String> {
        if (text.isBlank()) {
            return emptyList()
        }

        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var angleDepth = 0
        var braceDepth = 0
        var bracketDepth = 0
        var parenDepth = 0
        var inString = false
        var stringChar = '\u0000'

        fun flush() {
            val value = current.toString().trim()
            if (value.isNotEmpty()) {
                parts += value
            }
            current.clear()
        }

        for (index in 0 until text.length) {
            val char = text[index]
            current.append(char)
            if (inString) {
                if (char == stringChar && text.getOrNull(index - 1) != '\\') {
                    inString = false
                }
                continue
            }

            when (char) {
                '\'', '"' -> {
                    inString = true
                    stringChar = char
                }
                '<' -> angleDepth++
                '>' -> if (angleDepth > 0) angleDepth--
                '{' -> braceDepth++
                '}' -> if (braceDepth > 0) braceDepth--
                '[' -> bracketDepth++
                ']' -> if (bracketDepth > 0) bracketDepth--
                '(' -> parenDepth++
                ')' -> if (parenDepth > 0) parenDepth--
                ',' -> {
                    // Only braces/brackets/parens hard-block a split; an open `<` region
                    // splits ONLY when `<` is genuinely unclosed (malformed `T: Foo<, U`)
                    // so valid multi-arg generics like `Lua.PatternCaptures<P, 'find', B>`
                    // are never split on their inner commas.
                    val shouldSplit = when {
                        braceDepth > 0 || bracketDepth > 0 || parenDepth > 0 -> false
                        angleDepth == 0 -> true
                        else -> !hasClosingAngleAhead(text, index + 1, angleDepth) &&
                            looksLikeGenericParameterStart(text, index + 1)
                    }
                    if (shouldSplit) {
                        current.setLength(current.length - 1)
                        flush()
                        angleDepth = 0
                    }
                }
            }
        }

        flush()
        return parts
    }

    private fun hasClosingAngleAhead(text: String, fromIndex: Int, initialDepth: Int): Boolean {
        var depth = initialDepth
        var inStr = false
        var strCh = '\u0000'
        for (i in fromIndex until text.length) {
            val c = text[i]
            if (inStr) {
                if (c == strCh && text.getOrNull(i - 1) != '\\') inStr = false
                continue
            }
            when (c) {
                '\'', '"' -> { inStr = true; strCh = c }
                '<' -> depth++
                '>' -> {
                    depth--
                    if (depth == 0) return true
                }
            }
        }
        return false
    }

    private fun looksLikeGenericParameterStart(text: String, fromIndex: Int): Boolean {
        var i = fromIndex
        while (i < text.length && text[i].isWhitespace()) i++
        val first = text.getOrNull(i) ?: return false
        return first == '_' || first.isLetter() || (first == '.' && text.startsWith("...", i))
    }

    private fun parseAliasTag(content: String, lineInfo: DocLineInfo): AliasTagSyntax {
        val (nameToken, remainder) = splitTopLevelToken(content.trim())
        val parsedType = parseMultiTypePrefix(remainder)
        val (name, declaredTypeParameters) = parseNamedTypeHeader(nameToken)
        return AliasTagSyntax(
            name = name,
            declaredTypeParameters = declaredTypeParameters,
            targetTypeText = parsedType?.typeText,
            description = fallbackDescription(parsedType, remainder),
            range = tokenRange(lineInfo, name)
        )
    }

    private fun parseNamedTypeHeader(header: String): Pair<String, List<String>> {
        val trimmed = header.trim()
        val genericStart = trimmed.indexOf('<')
        if (genericStart == -1 || !trimmed.endsWith(">")) {
            return trimmed to emptyList()
        }

        // splitTopLevelTypeText already trims each part and drops blanks; strip optional
        // inline constraints/defaults/variadic prefix (`<F: table>`, `<T = any>`, `<...P>`).
        val params = splitTopLevelTypeText(trimmed.substring(genericStart + 1, trimmed.length - 1), ',')
            .mapNotNull { param ->
                val eqIndex = indexOfTopLevelChar(param, '=')
                val beforeEq = if (eqIndex == -1) param else param.substring(0, eqIndex).trim()
                val colonIndex = indexOfTopLevelChar(beforeEq, ':')
                val rawName = if (colonIndex == -1) beforeEq else beforeEq.substring(0, colonIndex).trim()
                rawName.removePrefix("...").trim().ifEmpty { null }
            }
        return trimmed.substring(0, genericStart).trim() to params
    }

    private fun parseMethodTag(content: String, lineInfo: DocLineInfo): MethodTagSyntax {
        val normalized = content.trim()
        if (normalized.isEmpty()) {
            return MethodTagSyntax(name = "", range = lineRange(lineInfo))
        }

        // A "fun(" prefix that is not the leading token ("Foo.bar fun(...)") splits the target
        // from the signature at "fun(" itself; otherwise the first "(" splits it ("fun(...)"
        // and "Foo.bar(...)" share the parenthesis branch, since a leading "fun(" has an
        // empty target prefix either way).
        val functionStart = normalized.indexOf("fun(")
        val signatureStart = if (functionStart > 0) functionStart else normalized.indexOf('(')
        if (signatureStart == -1) {
            val (className, methodName) = splitMethodTarget(normalized)
            return MethodTagSyntax(name = methodName, className = className, range = tokenRange(lineInfo, methodName))
        }

        val target = normalized.substring(0, signatureStart).trim()
        val (className, methodName) = splitMethodTarget(target)
        return MethodTagSyntax(
            name = methodName,
            className = className,
            signatureText = normalized.substring(signatureStart).trim(),
            range = tokenRange(lineInfo, methodName)
        )
    }

    private fun appendDescription(tag: DocTagSyntax, extra: String): DocTagSyntax {
        // Tags are built fresh inside a single parse and are not shared or hashed, so the
        // continuation lines can be merged in place instead of copying per concrete tag type.
        tag.description = combineDescription(tag.description, extra)
        return tag
    }

    private fun combineDescription(existing: String, extra: String): String {
        if (extra.isBlank()) return existing
        if (existing.isBlank()) return extra
        return "$existing\n$extra"
    }

    private fun appendUnionArm(tag: DocTagSyntax, line: String): DocTagSyntax {
        val armBody = line.removePrefix("|+").removePrefix("|>").removePrefix("|").trim()
        val parsedArm = parseTypePrefix(armBody) ?: return appendDescription(tag, line)
        val armType = parsedArm.typeText
        val armDesc = parsedArm.description.removePrefix("#").trim()

        fun combineUnion(existing: String?): String =
            if (existing.isNullOrBlank()) armType else "$existing | $armType"

        return when (tag) {
            is AliasTagSyntax -> tag.copy(
                targetTypeText = combineUnion(tag.targetTypeText),
                description = combineDescription(tag.description, armDesc)
            )
            is ParamTagSyntax -> tag.copy(
                typeText = combineUnion(tag.typeText),
                description = combineDescription(tag.description, armDesc)
            )
            is ReturnTagSyntax -> {
                val updatedTypes = if (tag.typeTexts.isEmpty()) {
                    listOf(armType)
                } else {
                    tag.typeTexts.dropLast(1) + "${tag.typeTexts.last()} | $armType"
                }
                tag.copy(
                    typeTexts = updatedTypes,
                    description = combineDescription(tag.description, armDesc)
                )
            }
            is TypeTagSyntax -> tag.copy(
                typeText = combineUnion(tag.typeText),
                description = combineDescription(tag.description, armDesc)
            )
            is FieldTagSyntax -> tag.copy(
                typeText = combineUnion(tag.typeText),
                description = combineDescription(tag.description, armDesc)
            )
            else -> appendDescription(tag, line)
        }
    }

    /**
     * Parses a comma-separated list of type prefixes (e.g. `---@type boolean, string # desc`)
     * in O(N) forward passes without quadratic backtracking or a word-count cap on trailing prose.
     */
    private fun parseMultiTypePrefix(text: String): ParsedTypeText? {
        val first = parseTypePrefix(text) ?: return null
        val types = StringBuilder(first.typeText)
        var remainder = first.description

        while (true) {
            val trimmedRem = remainder.trimStart()
            if (!trimmedRem.startsWith(",")) {
                break
            }
            val afterComma = trimmedRem.drop(1).trimStart()
            val next = parseTypePrefix(afterComma) ?: break
            types.append(", ").append(next.typeText)
            remainder = next.description
        }

        return ParsedTypeText(typeText = types.toString(), description = remainder.trim())
    }

    private fun parseTypePrefix(text: String): ParsedTypeText? {
        val normalized = text.trim()
        if (normalized.isEmpty()) {
            return null
        }

        val parsed = runCatching { TypeSyntaxParser.parsePrefix(normalized) }.getOrNull() ?: return null
        val trimmedRem = parsed.remainder.trimStart()
        val recovered = trimmedRem.takeIf { it.startsWith("|") || it.startsWith("&") }
            ?.let { recoverOperatorDelimitedTypePrefix(normalized) }
        if (recovered != null) {
            return recovered
        }

        val remainder = parsed.remainder.trim()
        val typeText = normalized.substring(0, parsed.endIndex).trimEnd()

        return typeText.takeIf(String::isNotBlank)?.let {
            ParsedTypeText(typeText = it, description = remainder)
        }
    }

    private fun recoverOperatorDelimitedTypePrefix(text: String): ParsedTypeText? {
        val candidateEnds = buildList {
            add(text.length)
            text.forEachIndexed { index, char ->
                if (char.isWhitespace()) {
                    add(index)
                }
            }
        }.distinct().sortedDescending()
            // Candidates are tried longest-first with a full parse each; a whitespace-heavy
            // prefix makes this quadratic. The real type prefix sits within the first few
            // longest candidates, so cap the attempts.
            .take(RECOVERY_CANDIDATE_LIMIT)

        candidateEnds.forEach { endIndex ->
            val typeCandidate = text.substring(0, endIndex).trimEnd()
            if (typeCandidate.isEmpty()) {
                return@forEach
            }
            if (TypeSyntaxParser.parseOrNull(typeCandidate) == null) {
                return@forEach
            }

            val description = text.substring(endIndex).trim()
            return ParsedTypeText(typeText = typeCandidate, description = description)
        }

        return null
    }

    private fun splitMethodTarget(target: String): Pair<String?, String> {
        val separatorIndex = maxOf(target.lastIndexOf('.'), target.lastIndexOf(':'))
        return if (separatorIndex == -1) null to target
        else target.substring(0, separatorIndex) to target.substring(separatorIndex + 1)
    }

    /** Shared tag-tail rule: the parsed type's description, else the unconsumed remainder text. */
    private fun fallbackDescription(parsedType: ParsedTypeText?, remainder: String): String {
        // The elvis RHS is only reached when parsedType is null (description is non-null),
        // so no extra null re-check is needed here.
        return parsedType?.description ?: remainder.takeIf { it.isNotBlank() }.orEmpty()
    }

    private fun extractVisibilityModifier(text: String): Pair<String?, String> {
        val (firstToken, remainder) = splitTopLevelToken(text.trim())
        return if (firstToken in VISIBILITY_MODIFIERS) {
            firstToken to remainder
        } else {
            null to text
        }
    }

    /**
     * Strips leading parenthesized EmmyLua/LuaLS attribute modifiers such as `(exact)`,
     * `(partial)`, `(readonly)`, `(mutable)`, `(deferred)` from a tag body.
     */
    private fun stripLeadingParenAttributes(text: String): Pair<List<String>, String> {
        var cursor = text
        var attrs: MutableList<String>? = null
        while (cursor.startsWith("(")) {
            val closeIdx = cursor.indexOf(')')
            if (closeIdx <= 1) break
            val inner = cursor.substring(1, closeIdx)
            val rest = cursor.substring(closeIdx + 1).trimStart()
            if (rest.isEmpty()) break
            // Attributes are comma-separated identifiers like `(exact)` or `(partial, exact)`.
            val parts = inner.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty() || !parts.all { part -> part.all { it.isLetterOrDigit() || it == '_' || it == '-' } }) {
                break
            }
            if (attrs == null) attrs = mutableListOf()
            attrs.addAll(parts)
            cursor = rest
        }
        return (attrs ?: emptyList()) to cursor
    }

    private fun normalizeCommentLine(trimmedRaw: String): String =
        trimmedRaw.removePrefix("---").removePrefix("--").removePrefix("-").trim()

    private fun lineRange(lineInfo: DocLineInfo): Range {
        return Range(
            start = Position(lineInfo.sourceLine, 1),
            end = Position(lineInfo.sourceLine, lineInfo.rawLine.length.coerceAtLeast(1) + 1)
        )
    }

    private fun tokenRange(lineInfo: DocLineInfo, token: String): Range {
        if (token.isBlank()) {
            return lineRange(lineInfo)
        }
        val normalizedLineStart = lineInfo.rawLine.indexOf(lineInfo.normalizedLine)
            .takeIf { it >= 0 }
            ?: 0
        val tokenOffset = lineInfo.normalizedLine.indexOf(token)
            .takeIf { it >= 0 }
            ?: lineInfo.rawLine.indexOf(token).takeIf { it >= 0 }
            ?: 0
        val column = normalizedLineStart + tokenOffset + 1
        return Range(
            start = Position(lineInfo.sourceLine, column),
            end = Position(lineInfo.sourceLine, column + token.length)
        )
    }


    private data class ParsedTypeText(
        val typeText: String,
        val description: String
    )

    private data class DocLineInfo(
        val sourceLine: Int,
        val rawLine: String,
        val normalizedLine: String
    )
}
