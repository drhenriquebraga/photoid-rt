package com.radioterapia.ai.csv

import com.radioterapia.ai.sync.PastaPacienteSmb
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** Valida uma geração completa do arquivo de identidade publicado pela instituição. */
internal object BasePacientesCsv {
    const val LIMITE = 8 * 1024 * 1024
    private const val CABECALHO = "NOME;PRONTUARIO;NASCIMENTO;PASTA_PACIENTE"
    private val dataIso = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
    private val diasPorMes = intArrayOf(31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)

    data class Paciente(val nome: String, val prontuario: String, val nascimento: String, val pasta: String)

    class Geracao(private val porProntuario: Map<String, Paciente>) {
        internal fun pacientes(): Collection<Paciente> = porProntuario.values

        fun buscar(prontuario: String): Paciente? =
            buscarParaRoteamento(prontuario)?.takeIf { it.prontuario == prontuario }

        // O SMB pode tratar diferenças de caixa como a mesma pasta. O envio
        // precisa enxergar esse registro e conferir o identificador original.
        fun buscarParaRoteamento(prontuario: String): Paciente? = porProntuario[chave(prontuario)]

        fun sugerir(fragmento: String): List<Paciente> {
            val trecho = chave(fragmento)
            if (trecho.isEmpty()) return emptyList()
            return porProntuario.asSequence()
                .filter { (prontuario, _) -> trecho in prontuario }
                .take(10).map { it.value }.toList()
        }
    }

    private fun chave(prontuario: String): String = prontuario.trim().uppercase(Locale.ROOT)

    fun ler(bytes: ByteArray): Geracao? {
        if (bytes.size !in 1..LIMITE) return null
        return try {
            val texto = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
            validar(texto)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun validar(texto: String): Geracao {
        val linhas = texto.lineSequence().iterator()
        require(linhas.hasNext() && linhas.next() == CABECALHO)
        val pacientes = linkedMapOf<String, Paciente>()
        val pastas = hashSetOf<String>()
        while (linhas.hasNext()) {
            val linha = linhas.next()
            if (linha.isEmpty() && !linhas.hasNext()) break
            val campos = lerLinha(linha)
            require(campos.size == 4 && campos.none { c -> c.any { it.isISOControl() || it == '\uFEFF' } })
            val (nome, prontuario, data, pasta) = campos
            require(nome.isNotBlank() && prontuario == prontuario.trim() && prontuario.isNotEmpty())
            if (pasta.isNotEmpty()) {
                require(pasta == pasta.trim() && pasta.length <= 255 && PastaPacienteSmb.segmentoSeguro(pasta))
                val identidade = requireNotNull(PastaPacienteSmb.identificar(pasta))
                require(identidade.prontuario == prontuario && identidade.novaSimulacao == null)
                val resultado = PastaPacienteSmb.resolver(nome, prontuario, listOf(PastaPacienteSmb.Candidata(pasta)))
                require(resultado is PastaPacienteSmb.Resultado.Encontrada && pastas.add(chave(pasta)))
            }
            val paciente = Paciente(nome, prontuario, nascimentoCanonico(data), pasta)
            require(pacientes.put(chave(prontuario), paciente) == null)
        }
        return Geracao(pacientes)
    }

    /** Campos de identidade não aceitam quebras de linha; aspas permitem ponto e vírgula. */
    private fun lerLinha(linha: String): List<String> {
        val campos = ArrayList<String>(4)
        var inicio = 0
        while (true) {
            var fim = inicio
            val valor = if (linha.getOrNull(inicio) == '"') {
                fim++
                buildString {
                    while (true) {
                        require(fim < linha.length)
                        val c = linha[fim++]
                        if (c != '"') append(c)
                        else if (linha.getOrNull(fim) == '"') {
                            append('"')
                            fim++
                        } else break
                    }
                }
            } else {
                val separador = linha.indexOf(';', inicio)
                fim = if (separador < 0) linha.length else separador
                linha.substring(inicio, fim).also { require('"' !in it) }
            }
            campos.add(valor)
            if (fim == linha.length) return campos
            require(campos.size < 4 && linha[fim] == ';')
            inicio = fim + 1
        }
    }

    private fun nascimentoCanonico(valor: String): String {
        if (valor.isEmpty()) return ""
        require(dataIso.matches(valor))
        val ano = valor.substring(0, 4).toInt()
        val mes = valor.substring(5, 7).toInt()
        val dia = valor.substring(8, 10).toInt()
        require(ano > 0 && mes in 1..12)
        val bissexto = ano % 4 == 0 && (ano % 100 != 0 || ano % 400 == 0)
        val dias = diasPorMes[mes - 1] + if (mes == 2 && bissexto) 1 else 0
        require(dia in 1..dias)
        return "${valor.substring(8, 10)}/${valor.substring(5, 7)}/${valor.substring(0, 4)}"
    }
}
