package top.mcfpp.compiletime

import top.mcfpp.antlr.mcfppParser
import top.mcfpp.model.scope.IScope
import top.mcfpp.model.function.Function

class CompileTimeFunction : Function {
    @Suppress("ConvertSecondaryConstructorToPrimary")
    constructor(name:String, namespace:String, context:mcfppParser.CurlBlockContext):super(name,namespace, context)

    fun setField(parent: IScope){
        this.scope = CompileTimeFunctionScope(parent)
    }

}
