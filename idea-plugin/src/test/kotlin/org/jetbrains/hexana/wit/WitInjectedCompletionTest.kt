package org.jetbrains.hexana.wit

import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.lang.injection.MultiHostInjector
import com.intellij.lang.injection.MultiHostRegistrar
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiLanguageInjectionHost
import com.intellij.psi.PsiLiteralExpression
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Keyword completion must see the text of an injected WIT file with the escapes of its host string decoded. */
class WitInjectedCompletionTest : BasePlatformTestCase() {
    override fun setUp() {
        super.setUp()
        InjectedLanguageManager.getInstance(project).registerMultiHostInjector(WitInStrings, testRootDisposable)
    }

    fun testKeywordsAfterAnEscapedLineBreak() {
        val strings = complete("""class A { String wit = "package a:b;\n<caret>"; }""")
        assertContainsElements(strings, "world", "interface")
    }

    fun testKeywordsAfterAnEscapedTabInsideAnInterface() {
        val strings = complete("""class A { String wit = "package a:b;\ninterface i {\n\t<caret>\n}"; }""")
        assertContainsElements(strings, "type", "record")
        assertDoesntContain(strings, "world", "interface")
    }

    private fun complete(text: String): List<String> {
        myFixture.configureByText("A.java", text)
        myFixture.completeBasic()
        assertInstanceOf(myFixture.file, org.jetbrains.hexana.wit.psi.WitPsiFile::class.java)
        return checkNotNull(myFixture.lookupElementStrings) { "One variant was inserted: ${myFixture.editor.document.text}" }
    }

    private object WitInStrings : MultiHostInjector {
        override fun getLanguagesToInject(registrar: MultiHostRegistrar, context: PsiElement) {
            registrar.startInjecting(WitLanguage)
                .addPlace(null, null, context as PsiLanguageInjectionHost, TextRange(1, context.textLength - 1))
                .doneInjecting()
        }

        override fun elementsToInjectIn(): List<Class<out PsiElement>> = listOf(PsiLiteralExpression::class.java)
    }
}
