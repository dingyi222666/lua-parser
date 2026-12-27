package io.github.dingyi222666.luaparser.semantic.types.model

sealed interface CallableType : Type {
    val callSignatures: List<FunctionType>
}

data class FunctionParameter(
    val name: String,
    val type: Type,
    val optional: Boolean = false,
    val vararg: Boolean = false
)

class FunctionType(
    val parameters: List<FunctionParameter> = emptyList(),
    val returnType: Type = UnknownType,
    val typeParameters: List<TypeParameterType> = emptyList(),
    name: String? = null
) : CallableType {
    private val explicitName: String? = name

    private val computedName: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        buildFunctionTypeName(parameters, returnType, typeParameters)
    }

    override val name: String
        get() = explicitName ?: computedName

    override val callSignatures: List<FunctionType>
        get() = listOf(this)

    operator fun component1(): List<FunctionParameter> = parameters
    operator fun component2(): Type = returnType
    operator fun component3(): List<TypeParameterType> = typeParameters
    operator fun component4(): String = name

    fun copy(
        parameters: List<FunctionParameter> = this.parameters,
        returnType: Type = this.returnType,
        typeParameters: List<TypeParameterType> = this.typeParameters,
        name: String? = if (
            parameters === this.parameters &&
            returnType === this.returnType &&
            typeParameters === this.typeParameters
        ) {
            explicitName
        } else {
            null
        }
    ): FunctionType = FunctionType(
        parameters = parameters,
        returnType = returnType,
        typeParameters = typeParameters,
        name = name
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FunctionType) return false
        if (parameters != other.parameters ||
            returnType != other.returnType ||
            typeParameters != other.typeParameters
        ) {
            return false
        }
        // When neither carries an explicit custom name, equal signature parts guarantee
        // identical derived names without forcing lazy string construction.
        if (explicitName == null && other.explicitName == null) return true
        return name == other.name
    }

    override fun hashCode(): Int {
        var result = parameters.hashCode()
        result = 31 * result + returnType.hashCode()
        result = 31 * result + typeParameters.hashCode()
        return result
    }

    override fun toString(): String =
        "FunctionType(parameters=$parameters, returnType=$returnType, typeParameters=$typeParameters, name=$name)"
}

class OverloadedFunctionType(
    override val callSignatures: List<FunctionType>,
    name: String? = null
) : CallableType {
    private val explicitName: String? = name

    private val computedName: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        callableSummary(callSignatures)
    }

    override val name: String
        get() = explicitName ?: computedName

    operator fun component1(): List<FunctionType> = callSignatures
    operator fun component2(): String = name

    fun copy(
        callSignatures: List<FunctionType> = this.callSignatures,
        name: String? = if (callSignatures === this.callSignatures) explicitName else null
    ): OverloadedFunctionType = OverloadedFunctionType(
        callSignatures = callSignatures,
        name = name
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OverloadedFunctionType) return false
        if (callSignatures != other.callSignatures) return false
        if (explicitName == null && other.explicitName == null) return true
        return name == other.name
    }

    override fun hashCode(): Int = callSignatures.hashCode()

    override fun toString(): String =
        "OverloadedFunctionType(callSignatures=$callSignatures, name=$name)"
}

private fun buildFunctionTypeName(
    parameters: List<FunctionParameter>,
    returnType: Type,
    typeParameters: List<TypeParameterType>
): String {
    val typeParameterText = typeParameters
        .takeIf { it.isNotEmpty() }
        ?.joinToString(prefix = "<", postfix = ">") { parameter ->
            parameter.constraint?.let { "${parameter.name}: ${it.displayName}" } ?: parameter.name
        }
        .orEmpty()

    val parameterText = parameters.joinToString(", ") { parameter ->
        buildString {
            if (parameter.name != "...") {
                append(parameter.name)
                if (parameter.optional) append('?')
                append(": ")
            }
            append(parameter.type.displayName)
            if (parameter.vararg && parameter.type !is VarargType) append("...")
        }
    }

    return "fun$typeParameterText($parameterText): ${returnType.displayName}"
}

/** A list row previews one signature; call-site queries select the actual overload. */
fun callableSummary(signatures: List<FunctionType>): String {
    val first = signatures.firstOrNull() ?: return "function"
    return first.displayName + if (signatures.size > 1) " (+${signatures.size - 1} overloads)" else ""
}
