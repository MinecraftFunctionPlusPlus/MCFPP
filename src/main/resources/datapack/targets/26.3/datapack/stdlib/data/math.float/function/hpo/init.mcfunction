#math.float:hpo/init

#浮点数
scoreboard objectives add float_sign dummy
scoreboard objectives add float_int0 dummy
scoreboard objectives add float_int1 dummy
scoreboard objectives add float_exp dummy

#临时对象初始化
data modify storage math.float:io double set value 0.0d
data modify storage math.float:io float set value 0.0f