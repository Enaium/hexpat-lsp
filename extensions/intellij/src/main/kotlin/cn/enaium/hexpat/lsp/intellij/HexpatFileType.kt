package cn.enaium.hexpat.lsp.intellij

import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

object HexpatFileType : LanguageFileType(HexpatLanguage) {
    override fun getName(): String = HexpatLSP.LANGUAGE_NAME

    override fun getDescription(): String = "ImHex Pattern Language"

    override fun getDefaultExtension(): String = "hexpat"

    override fun getIcon(): Icon =
        IconLoader.getIcon("/icons/normal.svg", HexpatLSP::class.java)
}
