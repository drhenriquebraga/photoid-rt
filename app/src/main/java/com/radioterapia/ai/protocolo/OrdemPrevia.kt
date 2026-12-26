package com.radioterapia.ai.protocolo

import com.radioterapia.ai.protocolo.ProtocoloStore.Pagina
import java.io.File

/** Índice base zero no PDF de origem. Um branco inserido pertence ao anexo/página seguinte. */
internal data class FacePrevia(val arquivo: File?, val indice: Int, val alvo: Int?, val nome: String)

/** Um anexo inteiro, inclusive seu verso, ou uma página avulsa na prévia de impressão. */
internal data class GrupoPrevia(val faces: List<FacePrevia>, val anexo: Pagina? = null, val branco: Boolean = false)

/** A ordem é um rascunho. Nenhum toque no popup mexe nos arquivos ou no protocolo salvo. */
internal class OrdemPrevia(
    private val abertura: List<FacePrevia>,
    grupos: List<GrupoPrevia>,
    private val rotuloBranco: String,
    private val rotuloAutomatico: String
) {
    var itens = grupos
        private set

    // A primeira página de uma cauda comum segue a ficha sem pareamento legado.
    // Com abertura "Nenhum" a posição do primeiro anexo já é ímpar.
    private fun reservar(posicao: Int, indice: Int, anexo: Pagina) =
        ProtocoloRenderer.precisaFolhaEmBranco(posicao, anexo.verso.isNotBlank(),
            inicioDaCauda = indice == 0 && abertura.isNotEmpty(),
            iniciarNaFrente = anexo.iniciarNaFrente, brancoAntes = anexo.brancoAntes)

    fun faces(): List<FacePrevia> = buildList {
        addAll(abertura)
        itens.forEachIndexed { i, grupo ->
            val anexo = grupo.anexo
            if (anexo?.let { reservar(size + 1, i, it) } ?: grupo.branco) {
                val auto = anexo != null && !anexo.brancoAntes
                add(FacePrevia(null, 0, i, if (auto) rotuloAutomatico else rotuloBranco))
            }
            grupo.faces.forEach { add(it.copy(alvo = i)) }
        }
    }

    fun mover(indice: Int, delta: Int) {
        itens = ProtocoloStore.moverItem(itens, indice, delta)
    }

    fun alternarBranco(indice: Int) {
        val grupo = itens[indice]
        val anexo = grupo.anexo
        substituir(indice, if (anexo == null) grupo.copy(branco = !grupo.branco)
            else grupo.copy(anexo = anexo.copy(brancoAntes = !anexo.brancoAntes, iniciarNaFrente = false)))
    }

    fun iniciarNaFrente(indice: Int, ativar: Boolean) {
        val grupo = itens[indice]
        val anexo = grupo.anexo ?: return
        substituir(indice, grupo.copy(anexo = anexo.copy(iniciarNaFrente = ativar, brancoAntes = false)))
    }

    private fun substituir(indice: Int, grupo: GrupoPrevia) {
        itens = itens.toMutableList().apply { set(indice, grupo) }
    }

    fun brancosParaImpressao(): Set<Int> =
        itens.filter { it.branco }.map { it.faces.single().indice + 1 }.toSet()
}
