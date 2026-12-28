package com.construct.messenger.ui.theme

import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File
import java.net.URLClassLoader

/**
 * `CTFont` and `Typography` stood in one file and initialized each other: whoever read a CTFont role
 * before the theme got a `Typography` with null styles, and the first Text crashed. A class is
 * initialized once per loader, so each order gets a loader of its own.
 */
class TypeInitOrderTest {
    private fun freshLoader() = URLClassLoader(
        System.getProperty("java.class.path").split(File.pathSeparator).map { File(it).toURI().toURL() }.toTypedArray(),
        ClassLoader.getSystemClassLoader().parent,
    )

    private fun rolesAfter(first: String) = freshLoader().use { loader ->
        val theme = "com.construct.messenger.ui.theme"
        Class.forName("$theme.$first", true, loader)
        val typography = Class.forName("$theme.TypographyKt", true, loader).getMethod("getTypography").invoke(null)
        val font = Class.forName("$theme.CTFont", true, loader)
        val roles = listOf(typography to typography.javaClass, font.getField("INSTANCE").get(null) to font)
        roles.flatMap { (owner, type) ->
            type.methods
                .filter { it.name.startsWith("get") && it.parameterCount == 0 && it.returnType.simpleName == "TextStyle" }
                .map { "${type.simpleName}.${it.name}" to it.invoke(owner) }
        }
    }

    @Test
    fun everyStyleIsSetWhicheverClassIsReadFirst() {
        for (first in listOf("CTFont", "TypographyKt", "TypeKt")) {
            val roles = rolesAfter(first)
            assert(roles.size > 20) { "found only ${roles.size} roles" }
            roles.forEach { (name, style) -> assertNotNull("$name is null when $first is read first", style) }
        }
    }
}
