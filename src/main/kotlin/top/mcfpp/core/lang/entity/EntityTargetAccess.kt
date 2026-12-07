package top.mcfpp.core.lang.entity

import top.mcfpp.command.Command
import top.mcfpp.lib.EntityFacts

/** 实体访问后端使用的目标接口，适用于普通目标和作用域内借用的执行者。 */
interface EntityTargetAccess {
    /** 当前可证明的实体选择范围、种类以及玩家限定。 */
    val entityFacts: EntityFacts

    /** 在生成命令的位置取得目标参数，作用域内的执行者可以先生成稳定的目标句柄。 */
    fun toEntityTargetCommand(): Command
}
