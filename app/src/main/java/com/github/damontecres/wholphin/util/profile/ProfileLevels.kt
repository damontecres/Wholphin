package com.github.damontecres.wholphin.util.profile

enum class AvcLevel(
    override val level: Int,
) : ProfileLevel {
    LEVEL_4_0(40),
    LEVEL_4_1(41),
    LEVEL_4_2(42),
    LEVEL_5_0(50),
    LEVEL_5_1(51),
    LEVEL_5_2(52),
    LEVEL_6_0(60),
    LEVEL_6_1(61),
    LEVEL_6_2(62),
}

enum class HevcLevel(
    private val _level: Int,
) : ProfileLevel {
    LEVEL_4_0(40),
    LEVEL_4_1(41),
    LEVEL_5_0(50),
    LEVEL_5_1(51),
    LEVEL_5_2(52),
    LEVEL_6_0(60),
    LEVEL_6_1(61),
    LEVEL_6_2(62),
    ;

    override val level: Int = _level * 3
}

interface ProfileLevel {
    val level: Int
}
