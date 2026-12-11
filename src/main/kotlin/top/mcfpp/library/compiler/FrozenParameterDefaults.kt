package top.mcfpp.library.compiler

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.model.function.FunctionParam
import top.mcfpp.type.MCFPPEnumType
import top.mcfpp.type.MCFPPLiteralType

internal fun FunctionParam.hasFrozenEnumDefault(): Boolean {
    val snapshot = defaultValue as? CompilerValue.Typed ?: return false
    val bound = defaultTypes[snapshot.type] ?: type.takeIf { it.typeId == snapshot.type }
    return bound is MCFPPEnumType || (bound as? MCFPPLiteralType)?.primitive is MCFPPEnumType
}
