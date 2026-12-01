package com.radioterapia.ai.sync.destino

/**
 * Caminho no servidor FTP e SFTP.
 *
 * GUARDA: a barra inicial do caminho remoto é preservada. «/dados/photoid» é
 * absoluto no servidor; «photoid» é relativo à pasta inicial do login. Tirar a
 * barra transformava o absoluto em relativo sem aviso: num servidor sem
 * chroot, «/dados/photoid» virava «/home/usuario/dados/photoid», o envio dava
 * certo, e a TI procurava os arquivos onde tinha mandado gravar e não achava
 * nada. Num servidor com chroot e pasta de upload («/upload»), o relativo
 * também cai no lugar errado.
 */
internal object CaminhoRemoto {

    /** Junta as partes num caminho só, absoluto se a primeira começar por barra. */
    fun juntar(vararg partes: String): String {
        val primeira = partes.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        val absoluto = primeira.startsWith("/") || primeira.startsWith("\\")
        val segmentos = partes.flatMap { it.split('/', '\\') }.map { it.trim() }.filter { it.isNotEmpty() }
        val corpo = segmentos.joinToString("/")
        return when {
            absoluto -> "/$corpo"
            else -> corpo
        }
    }

    /**
     * Cada nível da pasta, do mais alto ao mais fundo, para criar em ordem:
     * «/a/b» dá «/a» e «/a/b»; «a/b» dá «a» e «a/b».
     */
    fun niveis(pasta: String): List<String> {
        val absoluto = pasta.startsWith("/")
        val segmentos = pasta.split('/').filter { it.isNotEmpty() }
        return segmentos.indices.map { i ->
            (if (absoluto) "/" else "") + segmentos.subList(0, i + 1).joinToString("/")
        }
    }
}
