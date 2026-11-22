package top.mcfpp.model.function

import top.mcfpp.command.*
import top.mcfpp.lib.NamespaceID
import top.mcfpp.model.*
import top.mcfpp.model.compound.ObjectCompoundData
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.*
import top.mcfpp.util.LogProcessor
import top.mcfpp.model.function.Function.Companion.OwnerType

internal fun Function.signatureIdentifier(): String {
        val re = StringBuilder()
        for (p in normalParams) {
            re.append("_").append(p.typeName)
        }
        val full = identifier + re
        if ((NamespaceID(namespace, full).identifier + ".mcfunction").length <= 255) return full
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(re.toString().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
        val compact = identifier + "_signature_" + digest
        if ((NamespaceID(namespace, compact).identifier + ".mcfunction").length > 255)
            LogProcessor.error("Function declaration name '$identifier' exceeds the generated filename limit")
        return compact
    }

internal fun Function.runtimeResourceId(): NamespaceID {
        val emittedIdentifier = identifierWithParamType
        return if(ownerType == OwnerType.NONE){
            NamespaceID(namespace, emittedIdentifier)
        }else if(owner is ObjectCompoundData){
            NamespaceID(namespace, owner!!.identifier).appendIdentifier("static")
                .appendIdentifier(emittedIdentifier)
        }else{
            NamespaceID(namespace, owner!!.identifier).appendIdentifier(emittedIdentifier)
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
    val nID = "$namespace:$identifier"
    if(GlobalScope.functionTags[nID] == null){
        GlobalScope.functionTags[nID] = FunctionTag(namespace, identifier)
    }
    val qwq = GlobalScope.functionTags[nID]!!
    if(qwq.functions.contains(this)){
        LogProcessor.warn("Function $identifier already has tag $nID")
    }else{
        qwq.functions.add(this)
    }
    return this
}

internal fun Function.isEntrypoint(): Boolean {
        for (tag in tags){
            if(tags.equals(FunctionTag.TICK) || tags.equals(FunctionTag.LOAD)){
                return true
            }
        }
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
