package io.github.dingyi222666.luaparser.semantic.types.syntax

object TypeSyntaxParser {

    fun parse(text: String): TypeSyntax = Parser(text).parse(requireEof = true)

    fun parseOrNull(text: String): TypeSyntax? = try {
        parse(text)
    } catch (_: TypeSyntaxParseException) {
        null
    }

    fun parsePrefix(text: String): ParsedTypePrefix {
        val parser = Parser(text)
        val syntax = parser.parse(requireEof = false, allowBoundaryStop = true)
        return ParsedTypePrefix(
            syntax = syntax,
            endIndex = parser.currentIndex,
            remainder = text.substring(parser.currentIndex)
        )
    }

    data class ParsedTypePrefix(
        val syntax: TypeSyntax,
        val endIndex: Int,
        val remainder: String
    ) {
        val consumedLength: Int
            get() = endIndex
    }

    private class Parser(private val source: String) {
        private companion object {
            // Hoisted diagnostics literals: byte-identical fail/consume message groups
            // (several are test-pinned; values kept byte-identical).
            private const val EXPECTED_RPAREN_TO_CLOSE_FUNCTION_PARAMS = "Expected ')' to close function parameter list"
            private const val EXPECTED_VARARG_ELLIPSIS = "Expected '...' for vararg parameter"
            private const val EXPECTED_GT_TO_CLOSE_GENERIC_ARGS = "Expected '>' to close generic argument list"
            private const val EXPECTED_IDENTIFIER = "Expected identifier"
            private const val EXPECTED_STRING_LITERAL = "Expected string literal"
        }

        var currentIndex: Int = 0
            private set

        private var allowBoundaryStop: Boolean = false
        private var groupingDepth: Int = 0

        fun parse(requireEof: Boolean, allowBoundaryStop: Boolean = false): TypeSyntax {
            this.allowBoundaryStop = allowBoundaryStop
            // parsePrefix treats top-level commas as host/description boundaries (doc
            // consumers split multi-return themselves). Full parse keeps multi-return.
            val syntax = parseType(allowMultiReturn = !allowBoundaryStop)
            skipWhitespace()
            if (requireEof && !isAtEnd()) {
                fail("Unexpected trailing type tokens")
            }
            return syntax
        }

        private fun parseType(
            allowMultiReturn: Boolean = true,
            allowPostfixVararg: Boolean = true
        ): TypeSyntax {
            return if (allowMultiReturn) {
                parseMultiReturnType(allowPostfixVararg)
            } else {
                parseUnionType(allowPostfixVararg, allowFunctionMultiReturn = false)
            }
        }

        private fun parseMultiReturnType(allowPostfixVararg: Boolean): TypeSyntax {
            val types = mutableListOf(parseUnionType(allowPostfixVararg, allowFunctionMultiReturn = true))
            while (true) {
                skipWhitespace()
                val checkpoint = currentIndex
                if (!match(',')) {
                    break
                }
                if (allowBoundaryStop && !canParseContinuation { parseUnionType(allowPostfixVararg, allowFunctionMultiReturn = true) }) {
                    currentIndex = checkpoint
                    break
                }
                types.add(parseUnionType(allowPostfixVararg, allowFunctionMultiReturn = true))
            }
            return if (types.size == 1) types[0] else MultiReturnTypeSyntax(types)
        }

        private fun parseUnionType(
            allowPostfixVararg: Boolean,
            allowFunctionMultiReturn: Boolean = true
        ): TypeSyntax {
            val options = mutableListOf(parseIntersectionType(allowPostfixVararg, allowFunctionMultiReturn))
            while (true) {
                skipWhitespace()
                val checkpoint = currentIndex
                if (!match('|')) {
                    break
                }
                if (allowBoundaryStop && !canParseContinuation { parseIntersectionType(allowPostfixVararg, allowFunctionMultiReturn) }) {
                    currentIndex = checkpoint
                    break
                }
                options.add(parseIntersectionType(allowPostfixVararg, allowFunctionMultiReturn))
            }
            return if (options.size == 1) options[0] else UnionTypeSyntax(options)
        }

        private fun parseIntersectionType(
            allowPostfixVararg: Boolean,
            allowFunctionMultiReturn: Boolean = true
        ): TypeSyntax {
            val types = mutableListOf(parseSubtractionType(allowPostfixVararg, allowFunctionMultiReturn))
            while (true) {
                skipWhitespace()
                val checkpoint = currentIndex
                if (!match('&')) {
                    break
                }
                if (allowBoundaryStop && !canParseContinuation { parseSubtractionType(allowPostfixVararg, allowFunctionMultiReturn) }) {
                    currentIndex = checkpoint
                    break
                }
                types.add(parseSubtractionType(allowPostfixVararg, allowFunctionMultiReturn))
            }
            return if (types.size == 1) types[0] else IntersectionTypeSyntax(types)
        }

        private fun parseSubtractionType(
            allowPostfixVararg: Boolean,
            allowFunctionMultiReturn: Boolean = true
        ): TypeSyntax {
            var current = parsePostfixType(allowPostfixVararg, allowFunctionMultiReturn)
            while (true) {
                skipWhitespace()
                if (peek() != '-' || peek(1) == '-') {
                    break
                }
                val checkpoint = currentIndex
                advance()
                if (allowBoundaryStop) {
                    // At top level in doc comments (`---@param x string - description`),
                    // a hyphen can introduce prose. Only consume `-` at depth 0 when the
                    // RHS is an unmistakable type-subtraction literal/keyword (`nil`,
                    // `false`, `true`, quoted/numeric literal, or grouped type) AND ends
                    // at a valid type boundary. Inside `(...)`/`<...>`/`[...]`/`{...}`,
                    // any valid continuation type is accepted.
                    val allowedAtTopLevel = groupingDepth > 0 || isUnambiguousSubtractionRhsAhead()
                    if (!allowedAtTopLevel || !canParseContinuation { parsePostfixType(allowPostfixVararg, allowFunctionMultiReturn) }) {
                        currentIndex = checkpoint
                        break
                    }
                }
                current = SubtractionTypeSyntax(current, parsePostfixType(allowPostfixVararg, allowFunctionMultiReturn))
            }
            return current
        }

        private fun isUnambiguousSubtractionRhsAhead(): Boolean {
            val checkpoint = currentIndex
            skipWhitespace()
            val ch = peek()
            val result = when {
                ch == null -> false
                ch == '(' || ch == '\'' || ch == '"' || ch.isDigit() -> true
                peekKeyword("nil") || peekKeyword("false") || peekKeyword("true") -> true
                else -> false
            }
            currentIndex = checkpoint
            return result
        }

        private fun parsePostfixType(
            allowPostfixVararg: Boolean,
            allowFunctionMultiReturn: Boolean = true
        ): TypeSyntax {
            var current = parsePrimaryType(allowFunctionMultiReturn)

            while (true) {
                val beforeWhitespace = currentIndex
                skipWhitespace()
                current = when {
                    current is NamedTypeSyntax && peek() == '<' -> parseGenericOrIndexTableType(current)
                    allowPostfixVararg && startsWith("...") -> {
                        consumeText("...", "Expected '...' for vararg type")
                        VarargTypeSyntax(current)
                    }
                    match('[', ']') -> ArrayTypeSyntax(current)
                    currentIndex == beforeWhitespace && peek() == '[' -> parseIndexedAccessType(current)
                    match('?') -> NullableTypeSyntax(current)
                    else -> return current
                }
            }
        }

        private fun parseIndexedAccessType(baseType: TypeSyntax): TypeSyntax {
            consume('[', "Expected '[' to start indexed access type")
            groupingDepth++
            return try {
                val indexType = parseType(allowMultiReturn = false)
                skipWhitespace()
                consume(']', "Expected ']' to close indexed access type")
                IndexedAccessTypeSyntax(baseType, indexType)
            } finally {
                groupingDepth--
            }
        }

        private fun parsePrimaryType(allowFunctionMultiReturn: Boolean = true): TypeSyntax {
            skipWhitespace()

            if (isAtEnd()) {
                fail("Expected type annotation")
            }

            return when {
                isAsyncFunctionStart() -> parseAsyncFunctionType(allowFunctionMultiReturn)
                peekKeyword("fun") -> parseFunctionType(isAsync = false, allowFunctionMultiReturn = allowFunctionMultiReturn)
                isKeyOfStart() -> parseKeyOfType()
                peek() == '{' -> parseObjectType()
                peek() == '[' -> parseTupleType()
                startsWith("...") -> parseBareOrRejectPrefixVararg()
                peek() == '(' -> {
                    advance()
                    groupingDepth++
                    try {
                        val inner = parseType()
                        skipWhitespace()
                        consume(')', "Expected ')' to close grouped type")
                        inner
                    } finally {
                        groupingDepth--
                    }
                }

                peek() == '\'' || peek() == '"' -> LiteralTypeSyntax(parseQuotedText())
                peek()?.isDigit() == true || (peek() == '-' && peek(1)?.isDigit() == true) -> LiteralTypeSyntax(parseNumberLiteralText())
                else -> parseNamedOrKeywordType()
            }
        }

        private fun isAsyncFunctionStart(): Boolean {
            if (!peekKeyword("async")) return false
            val checkpoint = currentIndex
            currentIndex += 5
            skipWhitespace()
            if (peek() == '[') {
                advance()
                var depth = 1
                while (!isAtEnd() && depth > 0) {
                    when (advance()) {
                        '[' -> depth++
                        ']' -> depth--
                    }
                }
            }
            val isFun = peekKeyword("fun")
            currentIndex = checkpoint
            return isFun
        }

        private fun parseAsyncFunctionType(allowFunctionMultiReturn: Boolean = true): TypeSyntax {
            consumeKeyword("async")
            skipWhitespace()
            if (peek() == '[') {
                advance()
                var depth = 1
                while (!isAtEnd() && depth > 0) {
                    when (advance()) {
                        '[' -> depth++
                        ']' -> depth--
                    }
                }
            }
            return parseFunctionType(isAsync = true, allowFunctionMultiReturn = allowFunctionMultiReturn)
        }

        private fun isKeyOfStart(): Boolean {
            if (!peekKeyword("keyof")) return false
            val checkpoint = currentIndex
            currentIndex += 5
            val hasOperand = isTypeStartAhead()
            currentIndex = checkpoint
            return hasOperand
        }

        private fun parseKeyOfType(): TypeSyntax {
            consumeKeyword("keyof")
            return KeyOfTypeSyntax(parsePostfixType(allowPostfixVararg = false))
        }

        private fun parseBareOrRejectPrefixVararg(): TypeSyntax {
            val checkpoint = currentIndex
            consumeText("...", "Expected '...'")
            skipWhitespace()
            val boundary = isValidContinuationBoundary()
            if (boundary) {
                return VarargTypeSyntax(NamedTypeSyntax("any"))
            }
            // Inside grouped contexts such as `(true, ...R)` or `(...Lua.LocalValue)`, accept
            // LuaLS prefix spread syntax while keeping top-level `...string` rejected per contract.
            if (groupingDepth > 0) {
                return VarargTypeSyntax(parsePostfixType(allowPostfixVararg = false, allowFunctionMultiReturn = false))
            }
            currentIndex = checkpoint
            fail("Use postfix vararg syntax like 'T...'")
        }

        private fun parseFunctionType(
            isAsync: Boolean = false,
            allowFunctionMultiReturn: Boolean = true
        ): TypeSyntax {
            consumeKeyword("fun")
            skipWhitespace()
            val typeParameters = if (peek() == '<') parseTypeParameters() else emptyList()
            consume('(', "Expected '(' to start function parameter list")
            groupingDepth++
            val parameters = try {
                parseFunctionParameters()
            } finally {
                groupingDepth--
            }
            consume(')', EXPECTED_RPAREN_TO_CLOSE_FUNCTION_PARAMS)
            // The return annotation is optional: `fun(message: any)` is idiomatic in the
            // AndroLua/EmmyLua corpus and means "returns no values".
            val returnType = if (match(':')) {
                if (allowFunctionMultiReturn) {
                    parseFunctionReturnType()
                } else {
                    parseFunctionReturnItem(allowFunctionMultiReturn = false)
                }
            } else {
                NamedTypeSyntax("void")
            }
            return FunctionTypeSyntax(
                parameters = parameters,
                returnType = returnType,
                typeParameters = typeParameters,
                isAsync = isAsync
            )
        }

        private fun parseFunctionReturnType(): TypeSyntax {
            val types = mutableListOf(parseFunctionReturnItem(allowFunctionMultiReturn = true))
            while (true) {
                skipWhitespace()
                val checkpoint = currentIndex
                if (!match(',')) {
                    break
                }
                if (allowBoundaryStop && !canParseContinuation { parseFunctionReturnItem(allowFunctionMultiReturn = true) }) {
                    currentIndex = checkpoint
                    break
                }
                types.add(parseFunctionReturnItem(allowFunctionMultiReturn = true))
            }
            return if (types.size == 1) types[0] else MultiReturnTypeSyntax(types)
        }

        private fun parseFunctionReturnItem(allowFunctionMultiReturn: Boolean = true): TypeSyntax {
            skipWhitespace()
            // Named return slot in EmmyLua/LuaLS: `fun(): x: number, y: boolean`
            val checkpoint = currentIndex
            if (isIdentifierStart(peek())) {
                parseIdentifier()
                skipWhitespace()
                if (match(':')) {
                    return parseUnionType(allowPostfixVararg = true, allowFunctionMultiReturn = allowFunctionMultiReturn)
                }
                currentIndex = checkpoint
            }
            return parseUnionType(allowPostfixVararg = true, allowFunctionMultiReturn = allowFunctionMultiReturn)
        }

        private fun parseTypeParameters(): List<TypeParameterSyntax> {
            consume('<', "Expected '<' to start type parameter list")
            groupingDepth++
            try {
                val parameters = mutableListOf<TypeParameterSyntax>()
                skipWhitespace()

                if (match('>')) {
                    return parameters
                }

                while (true) {
                    skipWhitespace()
                    val vararg = if (startsWith("...")) {
                        consumeText("...", EXPECTED_VARARG_ELLIPSIS)
                        true
                    } else {
                        false
                    }
                    val name = parseIdentifier()
                    skipWhitespace()
                    val constraint = if (match(':')) parseType(allowMultiReturn = false) else null
                    skipWhitespace()
                    val defaultType = if (match('=')) parseType(allowMultiReturn = false) else null
                    parameters.add(
                        TypeParameterSyntax(
                            name = name,
                            constraint = constraint,
                            defaultType = defaultType,
                            vararg = vararg
                        )
                    )
                    skipWhitespace()
                    when {
                        match('>') -> return parameters
                        match(',') -> continue
                        else -> fail("Expected ',' or '>' in type parameter list")
                    }
                }
            } finally {
                groupingDepth--
            }
        }

        private fun parseFunctionParameters(): List<FunctionParameterSyntax> {
            val parameters = mutableListOf<FunctionParameterSyntax>()
            skipWhitespace()
            if (peek() == ')') {
                return parameters
            }

            while (true) {
                parameters.add(parseFunctionParameter())
                skipWhitespace()
                if (peek() == ')') {
                    return parameters
                }
                if (isAtEnd()) {
                    fail(EXPECTED_RPAREN_TO_CLOSE_FUNCTION_PARAMS)
                }
                if (!match(',')) {
                    fail("Expected ',' or ')' in function parameter list")
                }
            }
        }

        private fun parseFunctionParameter(): FunctionParameterSyntax {
            skipWhitespace()
            // Skip LuaLS parameter attribute annotations like `(readonly) v: table` or `(mutable) list: T[]`.
            skipParameterAttributes()
            // Prefix vararg parameter: `fun(...)` / `fun(...: any)` / `fun(...P)`. The postfix `T...` spelling
            // below is the canonical one, but EmmyLua/LuaLS docs use the prefix form.
            if (startsWith("...")) {
                consumeText("...", EXPECTED_VARARG_ELLIPSIS)
                skipWhitespace()
                val type = when {
                    match(':') -> parseType(allowMultiReturn = false, allowPostfixVararg = false)
                    isIdentifierStart(peek()) -> {
                        val packName = parseIdentifier()
                        skipWhitespace()
                        if (match(':')) {
                            parseType(allowMultiReturn = false, allowPostfixVararg = false)
                        } else {
                            NamedTypeSyntax(packName)
                        }
                    }
                    else -> NamedTypeSyntax("any")
                }
                return FunctionParameterSyntax(name = null, type = type, vararg = true)
            }

            val checkpoint = currentIndex
            if (isIdentifierStart(peek())) {
                val name = parseIdentifier()
                skipWhitespace()
                val optional = match('?')
                skipWhitespace()
                if (match(':')) {
                    val type = parseType(allowMultiReturn = false, allowPostfixVararg = false)
                    val vararg = if (startsWith("...")) {
                        consumeText("...", EXPECTED_VARARG_ELLIPSIS)
                        true
                    } else {
                        false
                    }
                    return FunctionParameterSyntax(name = name, type = type, optional = optional, vararg = vararg)
                }
                currentIndex = checkpoint
            }

            val type = parseType(allowMultiReturn = false, allowPostfixVararg = false)
            val vararg = if (startsWith("...")) {
                consumeText("...", EXPECTED_VARARG_ELLIPSIS)
                true
            } else {
                false
            }
            return FunctionParameterSyntax(name = null, type = type, vararg = vararg)
        }

        private fun skipParameterAttributes() {
            while (true) {
                skipWhitespace()
                if (peek() != '(') return
                val checkpoint = currentIndex
                advance()
                skipWhitespace()
                if (!isIdentifierStart(peek())) {
                    currentIndex = checkpoint
                    return
                }
                parseIdentifier()
                skipWhitespace()
                if (!match(')')) {
                    currentIndex = checkpoint
                    return
                }
                skipWhitespace()
                val next = peek()
                // Only accept as attribute if followed by a parameter start (another attr, vararg, or identifier)
                val looksLikeParamStart = next == '(' || startsWith("...") || isIdentifierStart(next)
                if (!looksLikeParamStart) {
                    currentIndex = checkpoint
                    return
                }
            }
        }

        private fun parseObjectType(): TypeSyntax {
            consume('{', "Expected '{' to start object type")
            groupingDepth++
            try {
                val fields = mutableListOf<ObjectFieldSyntax>()
                val indexers = mutableListOf<ObjectIndexerSyntax>()
                skipWhitespace()

                if (match('}')) {
                    return ObjectTypeSyntax()
                }

                while (true) {
                    skipWhitespace()
                    if (match('}')) {
                        return ObjectTypeSyntax(fields = fields, indexers = indexers)
                    }
                    if (peek() == '[') {
                        indexers.add(parseObjectIndexer())
                    } else {
                        fields.add(parseObjectField())
                    }

                    skipWhitespace()
                    when {
                        match('}') -> return ObjectTypeSyntax(fields = fields, indexers = indexers)
                        match(',') || match(';') -> continue
                        else -> fail("Expected ',' or '}' in object type")
                    }
                }
            } finally {
                groupingDepth--
            }
        }

        private fun parseObjectField(): ObjectFieldSyntax {
            val name = parseObjectFieldName()
            val optional = match('?')
            consume(':', "Expected ':' after object field name")
            val type = parseType(allowMultiReturn = false)
            return ObjectFieldSyntax(name = name, type = type, optional = optional)
        }

        private fun parseObjectFieldName(): ObjectFieldNameSyntax {
            skipWhitespace()
            return when (peek()) {
                '\'', '"' -> QuotedObjectFieldNameSyntax(parseQuotedText())
                else -> IdentifierObjectFieldNameSyntax(parseIdentifier())
            }
        }

        private fun parseObjectIndexer(): ObjectIndexerSyntax {
            consume('[', "Expected '[' to start object indexer")
            skipWhitespace()

            val checkpoint = currentIndex
            var keyName: String? = null
            if (isIdentifierStart(peek())) {
                val identifier = parseIdentifier()
                skipWhitespace()
                if (match(':')) {
                    keyName = identifier
                } else {
                    currentIndex = checkpoint
                }
            }

            val keyType = parseType(allowMultiReturn = false)
            consume(']', "Expected ']' to close object indexer")
            consume(':', "Expected ':' after object indexer")
            val valueType = parseType(allowMultiReturn = false)
            return ObjectIndexerSyntax(keyType = keyType, valueType = valueType, keyName = keyName)
        }

        private fun parseTupleType(): TypeSyntax {
            consume('[', "Expected '[' to start tuple type")
            groupingDepth++
            try {
                val elements = mutableListOf<TypeSyntax>()
                skipWhitespace()
                if (match(']')) {
                    return TupleTypeSyntax(elements)
                }

                while (true) {
                    skipWhitespace()
                    if (match(']')) {
                        return TupleTypeSyntax(elements)
                    }
                    elements.add(parseType(allowMultiReturn = false))
                    skipWhitespace()
                    when {
                        match(']') -> return TupleTypeSyntax(elements)
                        match(',') -> continue
                        else -> fail("Expected ',' or ']' in tuple type")
                    }
                }
            } finally {
                groupingDepth--
            }
        }

        private fun parseNamedOrKeywordType(): TypeSyntax {
            val identifier = parseQualifiedIdentifier()
            return when (identifier) {
                "true", "false", "nil" -> LiteralTypeSyntax(identifier)
                else -> NamedTypeSyntax(identifier)
            }
        }

        private fun parseTypeArguments(): List<TypeSyntax> {
            consume('<', "Expected '<' to start generic argument list")
            groupingDepth++
            try {
                val arguments = mutableListOf<TypeSyntax>()
                skipWhitespace()

                if (peek() == '>') {
                    advance()
                    return arguments
                }

                while (true) {
                    if (isAtEnd()) {
                        fail(EXPECTED_GT_TO_CLOSE_GENERIC_ARGS)
                    }

                    arguments.add(parseType(allowMultiReturn = false))
                    skipWhitespace()

                    when {
                        match('>') -> return arguments
                        isAtEnd() -> fail(EXPECTED_GT_TO_CLOSE_GENERIC_ARGS)
                        match(',') -> {
                            skipWhitespace()
                            if (isAtEnd()) {
                                fail(EXPECTED_GT_TO_CLOSE_GENERIC_ARGS)
                            }
                        }

                        else -> fail("Expected ',' or '>' in type list")
                    }
                }
            } finally {
                groupingDepth--
            }
        }

        private fun parseGenericOrIndexTableType(baseType: NamedTypeSyntax): TypeSyntax {
            val arguments = parseTypeArguments()
            return if (baseType.name == "table" && arguments.size == 2) {
                IndexTableTypeSyntax(keyType = arguments[0], valueType = arguments[1])
            } else {
                GenericTypeSyntax(baseType, arguments)
            }
        }

        private fun parseQualifiedIdentifier(): String {
            val builder = StringBuilder(parseIdentifier())
            while (true) {
                skipWhitespace()
                if (peek() != '.' || !isIdentifierStart(peek(1))) {
                    break
                }
                advance()
                builder.append('.')
                builder.append(parseIdentifier())
            }
            return builder.toString()
        }

        private fun isIdentifierStart(char: Char?): Boolean {
            return char?.let { it.isLetter() || it == '_' } == true
        }

        private fun isTypeStartAhead(): Boolean {
            val checkpoint = currentIndex
            skipWhitespace()
            val ch = peek()
            val result = when {
                ch == null -> false
                startsWith("...") -> {
                    if (groupingDepth > 0) {
                        true
                    } else {
                        val saved = currentIndex
                        currentIndex += 3
                        skipWhitespace()
                        val isBare = isValidContinuationBoundary()
                        currentIndex = saved
                        isBare
                    }
                }
                peekKeyword("fun") -> true
                ch == '{' || ch == '[' || ch == '(' || ch == '\'' || ch == '"' -> true
                ch.isDigit() -> true
                ch == '-' && peek(1)?.isDigit() == true -> true
                isIdentifierStart(ch) -> true
                else -> false
            }
            currentIndex = checkpoint
            return result
        }

        private fun canParseContinuation(parseOperand: () -> TypeSyntax): Boolean {
            val checkpoint = currentIndex
            if (!isTypeStartAhead()) {
                currentIndex = checkpoint
                return false
            }

            val parsedSuccessfully = runCatching { parseOperand() }.isSuccess
            if (!parsedSuccessfully) {
                currentIndex = checkpoint
                return false
            }

            skipWhitespace()
            // A continuation arm is kept only when the arm itself is a complete type
            // prefix: EOF, another type-syntax delimiter, or a Lua line comment that
            // terminates the type for doc-comment consumers (`string | number -- note`).
            // Non-boundary prose after a candidate arm (e.g. `trailing prose`) rejects
            // the arm so parsePrefix can stop before the operator without throwing.
            // Top-level multi-return is disabled for parsePrefix; this boundary check
            // still applies to nested multi-return (function returns) and to | / & arms.
            val validBoundary = isValidContinuationBoundary()
            currentIndex = checkpoint
            return validBoundary
        }

        private fun isValidContinuationBoundary(): Boolean {
            val boundary = peek() ?: return true
            if (boundary == ',' || boundary == '|' || boundary == '&' ||
                boundary == ')' || boundary == ']' || boundary == '}' ||
                boundary == '>' || boundary == '#'
            ) {
                return true
            }
            // Lua line comment starts a non-type tail after a complete arm.
            if (boundary == '-' && peek(1) == '-') {
                return true
            }
            return false
        }

        private fun parseIdentifier(): String {
            skipWhitespace()
            val start = currentIndex
            val first = peek() ?: fail(EXPECTED_IDENTIFIER)
            if (!first.isLetter() && first != '_') {
                fail(EXPECTED_IDENTIFIER)
            }
            advance()
            while (peek()?.let { it.isLetterOrDigit() || it == '_' } == true) {
                advance()
            }
            return source.substring(start, currentIndex)
        }

        private fun parseNumberLiteralText(): String {
            val start = currentIndex
            if (peek() == '-') {
                advance()
            }

            while (peek()?.isDigit() == true) {
                advance()
            }

            if (peek() == '.' && peek(1)?.isDigit() == true) {
                advance()
                while (peek()?.isDigit() == true) {
                    advance()
                }
            }

            return source.substring(start, currentIndex)
        }

        private fun parseQuotedText(): String {
            skipWhitespace()
            val quote = peek() ?: fail(EXPECTED_STRING_LITERAL)
            if (quote != '\'' && quote != '"') {
                fail(EXPECTED_STRING_LITERAL)
            }

            val start = currentIndex
            advance()
            while (!isAtEnd()) {
                val current = advance()
                if (current == quote && source.getOrNull(currentIndex - 2) != '\\') {
                    return source.substring(start, currentIndex)
                }
            }

            fail("Unterminated string literal")
        }

        private fun peekKeyword(keyword: String): Boolean {
            skipWhitespace()
            if (!source.startsWith(keyword, currentIndex)) {
                return false
            }
            val next = source.getOrNull(currentIndex + keyword.length)
            return next == null || (!next.isLetterOrDigit() && next != '_')
        }

        private fun consumeKeyword(keyword: String) {
            if (!peekKeyword(keyword)) {
                fail("Expected '$keyword'")
            }
            currentIndex += keyword.length
        }

        private fun consume(expected: Char, message: String) {
            if (!match(expected)) {
                fail(message)
            }
        }

        private fun consumeText(expected: String, message: String) {
            skipWhitespace()
            if (!source.startsWith(expected, currentIndex)) {
                fail(message)
            }
            currentIndex += expected.length
        }

        private fun match(vararg chars: Char): Boolean {
            skipWhitespace()
            if (chars.isEmpty() || currentIndex + chars.size > source.length) {
                return false
            }

            chars.forEachIndexed { index, char ->
                if (source[currentIndex + index] != char) {
                    return false
                }
            }

            currentIndex += chars.size
            return true
        }

        private fun startsWith(text: String): Boolean {
            skipWhitespace()
            return source.startsWith(text, currentIndex)
        }

        private fun peek(offset: Int = 0): Char? = source.getOrNull(currentIndex + offset)

        private fun advance(): Char {
            val current = source[currentIndex]
            currentIndex++
            return current
        }

        private fun skipWhitespace() {
            while (peek()?.isWhitespace() == true) {
                currentIndex++
            }
        }

        private fun isAtEnd(): Boolean = currentIndex >= source.length

        private fun fail(message: String): Nothing {
            val context = source.substring(currentIndex).take(20)
            val suffix = if (context.isEmpty()) "" else " at index $currentIndex near '$context'"
            throw TypeSyntaxParseException(message + suffix)
        }
    }
}

class TypeSyntaxParseException(message: String) : IllegalArgumentException(message)
