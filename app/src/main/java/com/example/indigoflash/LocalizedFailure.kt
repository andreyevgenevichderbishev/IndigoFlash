package com.example.indigoflash

internal interface LocalizedFailure {
    val messageId: Int
    val messageArgs: Array<out Any> get() = emptyArray()
}

internal class InvalidFlashData(override val messageId: Int, vararg override val messageArgs: Any) :
    IllegalArgumentException(), LocalizedFailure

internal class FlashStateFailure(override val messageId: Int) : IllegalStateException(), LocalizedFailure
