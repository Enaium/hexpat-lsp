package cn.enaium.hexpat.lsp.intellij

import com.intellij.lang.Language

object HexpatLanguage : Language(HexpatLSP.LANGUAGE_ID) {
    private fun readResolve(): Any = HexpatLanguage
}
