package top.mcfpp.model.function

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.command.*
import top.mcfpp.lib.NamespaceID
import top.mcfpp.model.*
import top.mcfpp.model.compound.ObjectCompoundData
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.StringHelper.toSnakeCase
import top.mcfpp.model.function.Function.Companion.OwnerType
import java.security.MessageDigest
import java.util.HexFormat

internal fun Function.signatureIdentifier(): String {
    val parameters = normalParams.map { it.type.typeId }
    val visited = hashSetOf<TypeId>()
    val identity = if (parameters.any { it.containsLiteral(visited) }) {
        CanonicalIdentityEncoding.functionParameters(parameters)
    } else {
        val suffix = normalParams.joinToString("") { "_${it.typeName}" }
        val full = identifier + suffix
        val limit = if (isDerivedImplementation || contextGenerated) 80 else 255
        if ((full.toSnakeCase() + ".mcfunction").length <= limit) return full
        CanonicalIdentityEncoding.functionParameters(parameters)
    }
    val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
    val compact = identifier + "_s" + HexFormat.of().formatHex(digest, 0, 12)
    if ((compact.toSnakeCase() + ".mcfunction").length > 255)
        LogProcessor.error("Function declaration name '$identifier' exceeds the generated filename limit")
    return compact
}

private fun TypeId.containsLiteral(visited: MutableSet<TypeId>): Boolean {
    if (!visited.add(this)) return false
    return when (this) {
        is TypeId.Specialized -> constructor == TypeId.Builtin(TypeCompositions.LITERAL) ||
            arguments.any { (it as? CompilerValue.TypeValue)?.id?.containsLiteral(visited) == true }
        is TypeId.Applied -> arguments.any { it.containsLiteral(visited) }
        is TypeId.Union -> alternatives.any { it.containsLiteral(visited) }
        else -> false
    }
}

internal fun Function.runtimeResourceId(emittedIdentifier: String = identifierWithParamType): NamespaceID {
        return if(ownerType == OwnerType.NONE){
            NamespaceID.fromSource(namespace, emittedIdentifier)
        }else if(owner is ObjectCompoundData){
            NamespaceID.fromSource(namespace, owner!!.identifier).child("static").child(emittedIdentifier)
        }else{
            NamespaceID.fromSource(namespace, owner!!.identifier).child(emittedIdentifier)
        }
    }

internal fun Function.sameFunctionDeclaration(other: Any?): Boolean {
    if (other !is Function || namespace != other.namespace || identifier != other.identifier || owner != other.owner) return false
    fun readonly(f: Function) = (f as? top.mcfpp.model.Generic<*>)?.readOnlyParams
        ?: (f as? NativeFunction)?.readOnlyParams ?: emptyList()
    return normalParams.map { it.type.typeId } == other.normalParams.map { it.type.typeId }
        && readonly(this).map { it.type.typeId } == readonly(other).map { it.type.typeId }
}

internal fun Function.renderFunctionSignature(): String {
    //参数
    val paramStr = StringBuilder(returnType.typeName).append(" ")
    //命名空间
    paramStr.append(this.namespace).append(":")
    //类名
    if(owner != null) {
        paramStr.append(owner!!.identifier)
        if(isStatic){
            paramStr.append(".Object")
        }
        paramStr.append(":")
    }
    paramStr.append("${identifier}(")
    for (i in normalParams.indices) {
        paramStr.append("${normalParams[i].typeName} ${normalParams[i].identifier}")
        if (i != normalParams.size - 1) {
            paramStr.append(",")
        }
    }
    paramStr.append(")")
    return paramStr.toString()
}

internal fun Function.addNamedFunctionTag(namespace: String, identifier: String): Function {
    val tag = GlobalScope.functionTags.getOrPut("$namespace:$identifier") { FunctionTag(namespace, identifier) }
    if (acceptsTag(tag)) {
        if (this in tag.functions) LogProcessor.warn("Function $namespaceID already has tag ${tag.namespaceID}")
        else tag.functions.add(this)
    }
    return this
}

internal fun Function.acceptsTag(tag: FunctionTag): Boolean {
    if (tag != FunctionTag.TICK && tag != FunctionTag.LOAD) return true
    val readonly = (this as? Generic<*>)?.readOnlyParams ?: (this as? NativeFunction)?.readOnlyParams.orEmpty()
    if (normalParams.isEmpty() && readonly.isEmpty()) return true
    LogProcessor.error("Function $namespaceID in ${tag.namespaceID} must have no parameters")
    return false
}

internal fun Function.renderFunctionCommands(): String {
        val qwq: StringBuilder = StringBuilder()
        for (s in commands) {
            qwq.append(s).append("\n")
        }
        return qwq.toString()
    }

internal fun Function.parameterTypes(): ArrayList<MCFPPType> {
        val re = ArrayList<MCFPPType>()
        for (p in normalParams) {
            re.add(p.type)
        }
        return re
    }

internal fun Function.copyDeclarationMetadata(function: Function) {
    typePredicate = function.typePredicate
    this.receiverless = function.receiverless
    this.accessModifier = function.accessModifier
    this.ast = function.ast
    this.bodyHandle = function.bodyHandle
    this.declarationFile = function.declarationFile
    this.declarationEnvironment = function.declarationEnvironment
    this.structuredSignatureBindings = function.structuredSignatureBindings
    this.sourceDeclarationContext = function.sourceDeclarationContext
    this.contextParametersPrepared = true
    this.declaredContextParameters.addAll(function.contextParams.map { FunctionParam(it.type, it.identifier, this) })
    this.document = function.document.copy()
    this.isDerivedImplementation = function.isDerivedImplementation
    this.isCollectionHelper = function.isCollectionHelper
    this.boundReadonlyNames = function.boundReadonlyNames
}
