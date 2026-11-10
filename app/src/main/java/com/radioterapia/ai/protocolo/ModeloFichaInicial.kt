package com.radioterapia.ai.protocolo

/** Abertura da ficha impressa. Os ids são parte do formato de configuração. */
enum class ModeloFichaInicial(val id: String, val ajustavel: Boolean = false) {
    PADRAO("padrao"),
    PAINEL("painel", ajustavel = true),
    PAINEL_RETRATO("painel_retrato", ajustavel = true),
    NENHUM("nenhum"),
    PDF_PROPRIO("pdf_proprio");

    fun chavePosicao(tipo: String): String = "$id:$tipo"

    companion object {
        const val TIPO_FOTOS = "fotos"
        const val TIPO_TIMEOUT = "timeout"
        const val TIPO_RUBRICARIO = "rubricario"

        /** Modelos retirados (capa, conferencia e marca) voltam ao Padrão. */
        fun deId(id: String): ModeloFichaInicial = entries.firstOrNull { it.id == id } ?: PADRAO

        internal fun chavePosicaoValida(chave: String): Boolean =
            chave.substringAfter(':') in setOf(TIPO_FOTOS, TIPO_TIMEOUT, TIPO_RUBRICARIO) &&
                deId(chave.substringBefore(':')).ajustavel
    }
}
