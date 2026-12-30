package org.jetbrains.hexana.run

import java.lang.reflect.Proxy

/** An instance of the interface [T] whose methods return what [answer] says, or a default. */
internal inline fun <reified T : Any> fake(crossinline answer: (name: String, arguments: Array<out Any?>) -> Any?): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { self, method, arguments ->
        when (method.name) {
            "equals" -> self === arguments[0]
            "hashCode" -> System.identityHashCode(self)
            "toString" -> "fake ${T::class.java.simpleName}"
            else -> {
                val result = answer(method.name, arguments ?: emptyArray())
                when {
                    method.returnType == Void.TYPE -> null
                    result == null && method.returnType == Boolean::class.javaPrimitiveType -> false
                    else -> result
                }
            }
        }
    } as T
