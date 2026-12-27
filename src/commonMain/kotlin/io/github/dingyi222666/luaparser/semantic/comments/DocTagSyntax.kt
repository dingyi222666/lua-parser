package io.github.dingyi222666.luaparser.semantic.comments

import io.github.dingyi222666.luaparser.parser.ast.node.Range

sealed interface DocTagSyntax {
    val tagName: String

    /** Mutable so the parser's continuation-line merge can update it in place during a parse. */
    var description: String

    val range: Range?
}

data class ParamTagSyntax(
    val name: String,
    val typeText: String? = null,
    val optional: Boolean = false,
    val vararg: Boolean = false,
    override var description: String = "",
    override val range: Range? = null
) : DocTagSyntax {
    override val tagName: String = "param"
}

data class ReturnTagSyntax(
    val typeTexts: List<String> = emptyList(),
    override var description: String = "",
    override val range: Range? = null
) : DocTagSyntax {
    override val tagName: String = "return"
}

data class TypeTagSyntax(
    val typeText: String,
    override var description: String = "",
    override val range: Range? = null
) : DocTagSyntax {
    override val tagName: String = "type"
}

data class ClassTagSyntax(
    val name: String,
    val parentName: String? = null,
    val declaredTypeParameters: List<String> = emptyList(),
    val attributes: List<String> = emptyList(),
    override var description: String = "",
    override val range: Range? = null
) : DocTagSyntax {
    override val tagName: String = "class"
}

data class JavaClassTagSyntax(
    val className: String,
    override var description: String = "",
    override val range: Range? = null
) : DocTagSyntax {
    override val tagName: String = "java-class"
}

data class FieldTagSyntax(
    val name: String,
    val typeText: String? = null,
    val optional: Boolean = false,
    val visibility: String? = null,
    val isIndexed: Boolean = false,
    val keyTypeText: String? = null,
    override var description: String = "",
    override val range: Range? = null
) : DocTagSyntax {
    override val tagName: String = "field"
}

data class GenericParameterSyntax(
    val name: String,
    val constraintText: String? = null,
    val defaultTypeText: String? = null,
    val vararg: Boolean = false,
    val range: Range? = null
)

data class GenericTagSyntax(
    val parameters: List<GenericParameterSyntax> = emptyList(),
    override var description: String = "",
    override val range: Range? = null
) : DocTagSyntax {
    override val tagName: String = "generic"
}

data class AliasTagSyntax(
    val name: String,
    val declaredTypeParameters: List<String> = emptyList(),
    val targetTypeText: String? = null,
    override var description: String = "",
    override val range: Range? = null
) : DocTagSyntax {
    override val tagName: String = "alias"
}

data class OverloadTagSyntax(
    val signatureText: String,
    override var description: String = "",
    override val range: Range? = null
) : DocTagSyntax {
    override val tagName: String = "overload"
}

data class MethodTagSyntax(
    val name: String,
    val className: String? = null,
    val signatureText: String? = null,
    override var description: String = "",
    override val range: Range? = null
) : DocTagSyntax {
    override val tagName: String = "method"
}

enum class CastMode {
    REPLACE,
    ADD,
    REMOVE
}

data class CastTagSyntax(
    val targetName: String,
    val typeText: String? = null,
    val mode: CastMode = CastMode.REPLACE,
    override var description: String = "",
    override val range: Range? = null
) : DocTagSyntax {
    override val tagName: String = "cast"
}

data class VarargTagSyntax(
    val typeText: String? = null,
    override var description: String = "",
    override val range: Range? = null
) : DocTagSyntax {
    override val tagName: String = "vararg"
}

data class UnknownTagSyntax(
    override val tagName: String,
    val content: String,
    override var description: String = "",
    override val range: Range? = null
) : DocTagSyntax
