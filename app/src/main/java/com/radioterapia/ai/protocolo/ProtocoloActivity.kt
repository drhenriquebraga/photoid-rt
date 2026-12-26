package com.radioterapia.ai.protocolo

import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import com.radioterapia.ai.BaseActivity
import com.radioterapia.ai.R
import com.radioterapia.ai.pdf.PdfBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Edita um protocolo: nome, miniatura e as páginas que ele acrescenta à ficha.
 *
 * O PROTOCOLO PADRÃO É EDITÁVEL como qualquer outro — o nome e a miniatura dele
 * mudam, e ele até pode ganhar páginas. O que não se faz é excluí-lo, e essa
 * regra mora no [ProtocoloStore], não aqui: proibir só na tela deixaria o
 * caminho aberto para qualquer outro código apagar o padrão sem perceber.
 *
 * OS ARQUIVOS SÃO COPIADOS para dentro da pasta do protocolo, e não referenciados
 * de onde o usuário escolheu. Um Uri de SAF é uma permissão dada a este tablet;
 * na exportação para outro ele apontaria para o nada, e a ficha sairia sem as
 * páginas — em silêncio, que é o pior jeito de falhar num documento clínico.
 *
 * CADA PDF TEM UM NOME, sugerido pelo nome do arquivo escolhido e editável na
 * calibração, e a ordem da lista é a ordem de impressão, mudada pelas setas.
 * Nome e ordem vão a disco na hora, como tudo o que mexe nas páginas.
 */
class ProtocoloActivity : BaseActivity() {

    override fun tituloPadrao(): String = getString(R.string.prot_titulo)

    private lateinit var store: ProtocoloStore
    private lateinit var atual: ProtocoloStore.Protocolo
    private lateinit var lista: LinearLayout
    private lateinit var listaIniciais: LinearLayout
    private lateinit var imgMini: ImageView

    /**
     * Frente cuja folha está esperando um verso.
     *
     * Guardado num campo porque o seletor de arquivo do sistema volta por
     * callback, e ali não há como saber em qual linha o usuário tocou.
     */
    private var frenteAguardandoVerso: String = ""
    private var frenteInicialAguardandoVerso = false

    /**
     * Páginas de cada PDF da frente, lidas uma vez por arquivo. O nome da cópia
     * nunca é reaproveitado, então o número não muda; sem esta memória, cada
     * toque numa seta reabriria todos os PDFs na thread principal.
     */
    private val folhasPorArquivo = HashMap<String, Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_protocolo)
        store = ProtocoloStore(this)

        // GUARDA: recriada pelo sistema (giro, processo reciclado com o seletor
        // de arquivo aberto), a tela volta ao MESMO id. Protocolo novo ganha
        // lugar na lista ao receber o primeiro PDF; com um id novo a cada
        // recriação, aquele ficaria na lista sem nome e o Salvar criaria outro.
        val idSalvo = savedInstanceState?.getString(ESTADO_ID)
        val id = idSalvo ?: intent.getStringExtra(EXTRA_ID)
        atual = (id?.let { store.obter(it) })
            ?: ProtocoloStore.Protocolo(
                idSalvo?.takeIf { ProtocoloStore.idValido(it) } ?: store.novoId(), "", false)
        frenteAguardandoVerso = savedInstanceState?.getString(ESTADO_VERSO).orEmpty()
        frenteInicialAguardandoVerso = savedInstanceState?.getBoolean(ESTADO_VERSO_INICIAL) ?: false
        savedInstanceState?.getString(ESTADO_ABERTURA)?.let {
            val rascunho = ProtocoloStore.deJson(JSONObject(it))
            if (rascunho != null) atual = atual.copy(
                modeloInicial = rascunho.modeloInicial, ajustesIniciais = rascunho.ajustesIniciais)
        }

        lista = findViewById(R.id.listaProtPaginas)
        listaIniciais = findViewById(R.id.listaProtPaginasIniciais)
        imgMini = findViewById(R.id.imgProtMiniatura)
        val edtNome = findViewById<EditText>(R.id.edtProtNome)
        edtNome.setText(atual.nome)

        montarSeletorInicial()
        montarSeletorRubricario()

        findViewById<Button>(R.id.btnProtMiniatura).setOnClickListener {
            try { escolherMiniatura.launch(arrayOf("image/*")) }
            catch (_: Exception) {
                Toast.makeText(this, R.string.gallery_fail, Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<Button>(R.id.btnProtGirarMini).setOnClickListener {
            if (atual.miniatura.isBlank()) {
                Toast.makeText(this, R.string.prot_sem_miniatura, Toast.LENGTH_SHORT).show()
            } else if (store.girarMiniatura(atual)) {
                desenharMiniatura()
            } else {
                Toast.makeText(this, R.string.gallery_fail, Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<Button>(R.id.btnProtAddPagina).setOnClickListener {
            abrirSeletorPdf(escolherPdf)
        }
        findViewById<Button>(R.id.btnProtPrevia).setOnClickListener {
            val original = atual
            PreviaFrenteVerso.protocolo(this, original) { novas ->
                if (novas == original.paginas) true
                else if (atual.paginas != original.paginas ||
                    store.obter(original.id)?.paginas != original.paginas ||
                    !gravarPaginas(false) { novas }) {
                    avisarFalhaAoGravar()
                    false
                } else {
                    desenharPaginas()
                    true
                }
            }
        }
        findViewById<Button>(R.id.btnProtAddPaginaInicial).setOnClickListener {
            abrirSeletorPdf(escolherPdfInicial)
        }
        findViewById<Button>(R.id.btnProtCalibrarInicio).setOnClickListener {
            escolherPaginaDoModelo(atual.modeloInicial)
        }
        findViewById<Button>(R.id.btnProtCancelar).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnProtSalvar).setOnClickListener {
            val nome = edtNome.text.toString().trim()
            if (nome.isBlank()) {
                Toast.makeText(this, R.string.prot_falta_nome, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val erroModelo = when (atual.modeloInicial) {
                ModeloFichaInicial.PDF_PROPRIO ->
                    R.string.prot_inicio_sem_pdf.takeUnless { temPdf(inicial = true) }
                ModeloFichaInicial.NENHUM ->
                    R.string.prot_inicio_sem_finais.takeUnless { temPdf(inicial = false) }
                else -> null
            }
            if (erroModelo != null) {
                Toast.makeText(this, erroModelo, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            atual = atual.copy(nome = nome)
            if (store.salvar(atual)) {
                setResult(Activity.RESULT_OK); finish()
            } else {
                Toast.makeText(this, R.string.export_zip_fail, Toast.LENGTH_LONG).show()
            }
        }

        desenharMiniatura()
        desenharPaginas()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (this::atual.isInitialized) {
            outState.putString(ESTADO_ID, atual.id)
            // Apenas os ajustes e a escolha em rascunho. Os PDFs já estão no store.
            val abertura = atual.copy(paginas = emptyList(), paginasIniciais = emptyList())
            outState.putString(ESTADO_ABERTURA, ProtocoloStore.protocoloParaJson(abertura).toString())
        }
        outState.putString(ESTADO_VERSO, frenteAguardandoVerso)
        outState.putBoolean(ESTADO_VERSO_INICIAL, frenteInicialAguardandoVerso)
    }

    private fun montarSeletorInicial() {
        val sp = findViewById<android.widget.Spinner>(R.id.spProtInicio)
        // ESTADO_ABERTURA guarda o id do modelo, mesmo quando a ordem do seletor muda.
        sp.isSaveFromParentEnabled = false
        val modelos = ModeloFichaInicial.entries
        sp.adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            modelos.map { getString(tituloDoModelo(it)) })
        sp.setSelection(modelos.indexOf(atual.modeloInicial))
        desenharSeletorInicial()
        sp.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(pai: android.widget.AdapterView<*>?, v: View?,
                                        pos: Int, id: Long) {
                atual = atual.copy(modeloInicial = modelos[pos])
                desenharSeletorInicial()
            }

            override fun onNothingSelected(pai: android.widget.AdapterView<*>?) {}
        }
    }

    @StringRes
    private fun tituloDoModelo(modelo: ModeloFichaInicial): Int = when (modelo) {
        ModeloFichaInicial.PADRAO -> R.string.prot_inicio_padrao
        ModeloFichaInicial.PAINEL -> R.string.prot_inicio_painel
        ModeloFichaInicial.PAINEL_RETRATO -> R.string.prot_inicio_painel_retrato
        ModeloFichaInicial.NENHUM -> R.string.prot_inicio_nenhum
        ModeloFichaInicial.PDF_PROPRIO -> R.string.prot_inicio_proprio
    }

    private fun desenharSeletorInicial() {
        val modelo = atual.modeloInicial
        val pdfProprio = modelo == ModeloFichaInicial.PDF_PROPRIO
        findViewById<View>(R.id.areaProtPdfInicial).visibility = if (pdfProprio) View.VISIBLE else View.GONE
        findViewById<View>(R.id.areaProtRubricario).visibility =
            if (pdfProprio || modelo == ModeloFichaInicial.NENHUM) View.GONE else View.VISIBLE
        findViewById<View>(R.id.btnProtCalibrarInicio).visibility =
            if (modelo.ajustavel) View.VISIBLE else View.GONE
        val ajuda = when (modelo) {
            ModeloFichaInicial.PDF_PROPRIO -> R.string.prot_inicio_pdf_ajuda
            ModeloFichaInicial.NENHUM -> R.string.prot_inicio_nenhum_ajuda
            else -> null
        }
        findViewById<TextView>(R.id.txtProtInicioDetalhes).apply {
            visibility = if (ajuda == null) View.GONE else View.VISIBLE
            if (ajuda != null) setText(ajuda)
        }
    }

    private fun escolherPaginaDoModelo(modelo: ModeloFichaInicial) {
        val paginas = listOf(
            ModeloFichaInicial.TIPO_FOTOS to R.string.prot_inicio_fotos,
            ModeloFichaInicial.TIPO_TIMEOUT to R.string.prot_inicio_timeout,
            ModeloFichaInicial.TIPO_RUBRICARIO to R.string.prot_rubricario
        )
        AlertDialog.Builder(this)
            .setTitle(tituloDoModelo(modelo))
            .setItems(paginas.map { getString(it.second) }.toTypedArray()) { _, indice ->
                val (tipo, titulo) = paginas[indice]
                ajustarPaginaDoModelo(modelo, tipo, titulo)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun ajustarPaginaDoModelo(
        modelo: ModeloFichaInicial, tipo: String, @StringRes titulo: Int
    ) {
        val cfg = com.radioterapia.ai.AppConfig(this)
        val chave = modelo.chavePosicao(tipo)
        val ajuste = atual.posicaoInicial(tipo)
        val folha = PdfBuilder.geometriaPaginaInicial(
            modelo, tipo, cfg.rubricarioRetrato, cfg.pdfMargemMm)
        // Arredonda para dentro da área quando o papel foi convertido de pontos para mm.
        val esquerda = kotlin.math.ceil(folha.esquerdaMm)
        val direita = kotlin.math.floor(folha.direitaMm)
        val topo = kotlin.math.ceil(folha.topoEtiquetaMm)
        val base = kotlin.math.floor(folha.baseEtiquetaMm)
        val minimoLogoX = kotlin.math.ceil(folha.larguraMm - folha.direitaMm)
        val maximoLogoX = kotlin.math.floor(folha.larguraMm - esquerda - LOGO_LARGURA_MAX_MM)
        val maximoLogoY = base - LOGO_ALTURA_MAX_MM
        val maximoEtqW = minOf(ProtocoloStore.ETQ_MAX_W, direita - esquerda)
        val maximoEtqH = minOf(ProtocoloStore.ETQ_MAX_H, base - topo)
        val pos = ajuste ?: ProtocoloStore.Posicao(
            etqXmm = esquerda,
            etqYmm = topo,
            etqWmm = cfg.pdfEtiquetaLarguraMm.toFloat().coerceIn(ETQ_LARGURA_MIN_MM, maximoEtqW),
            etqHmm = cfg.pdfEtiquetaAlturaMm.toFloat().coerceIn(ETQ_ALTURA_MIN_MM, maximoEtqH),
            logoAtivo = true,
            logoXmm = minimoLogoX,
            logoYmm = topo
        )
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(12))
        }
        val etq = form.caixa(R.string.prot_usar_etiqueta, pos.etqAtiva)
        val etqX = form.campoMm(R.string.prot_inicio_esquerda_mm, pos.etqXmm)
        val etqY = form.campoMm(R.string.prot_inicio_topo_mm, pos.etqYmm)
        val etqW = form.campoMm(R.string.pdf_label_width_mm, pos.etqWmm)
        val etqH = form.campoMm(R.string.pdf_label_height_mm, pos.etqHmm)
        etq.habilitarCampos(etqX, etqY, etqW, etqH)

        val logo = form.caixa(R.string.prot_usar_logo, pos.logoAtivo)
        val logoX = form.campoMm(R.string.prot_inicio_direita_mm, pos.logoXmm)
        val logoY = form.campoMm(R.string.prot_inicio_topo_mm, pos.logoYmm)
        logo.habilitarCampos(logoX, logoY)

        val builder = AlertDialog.Builder(this)
            .setTitle(titulo)
            .setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save, null)
        if (ajuste != null) builder.setNeutralButton(R.string.prot_inicio_restaurar, null)
        val dialog = builder.show()
        dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
            atual = atual.copy(ajustesIniciais = atual.ajustesIniciais - chave)
            dialog.dismiss()
        }
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val w = etqW.medida(pos.etqWmm, ETQ_LARGURA_MIN_MM, maximoEtqW) ?: return@setOnClickListener
            val h = etqH.medida(pos.etqHmm, ETQ_ALTURA_MIN_MM, maximoEtqH) ?: return@setOnClickListener
            val x = etqX.medida(pos.etqXmm, esquerda, direita - w) ?: return@setOnClickListener
            val y = etqY.medida(pos.etqYmm, topo, base - h) ?: return@setOnClickListener
            val lx = logoX.medida(pos.logoXmm, minimoLogoX, maximoLogoX) ?: return@setOnClickListener
            val ly = logoY.medida(pos.logoYmm, topo, maximoLogoY) ?: return@setOnClickListener
            val novo = ProtocoloStore.Posicao(
                etqAtiva = etq.isChecked, etqXmm = x, etqYmm = y, etqWmm = w, etqHmm = h,
                logoAtivo = logo.isChecked, logoXmm = lx, logoYmm = ly
            )
            atual = atual.copy(ajustesIniciais = atual.ajustesIniciais + (chave to novo))
            dialog.dismiss()
        }
    }

    private fun LinearLayout.caixa(@StringRes titulo: Int, marcada: Boolean): CheckBox =
        CheckBox(this@ProtocoloActivity).apply {
            setText(titulo)
            isChecked = marcada
            this@caixa.addView(this)
        }

    private fun LinearLayout.campoMm(@StringRes titulo: Int, valor: Float): EditText {
        val campo = EditText(this@ProtocoloActivity).apply {
            id = View.generateViewId()
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine()
            setText(formatarMm(valor))
        }
        addView(TextView(this@ProtocoloActivity).apply {
            setText(titulo)
            labelFor = campo.id
        })
        addView(campo)
        return campo
    }

    private fun CheckBox.habilitarCampos(vararg campos: EditText) {
        campos.forEach { it.isEnabled = isChecked }
        setOnCheckedChangeListener { _, marcado -> campos.forEach { it.isEnabled = marcado } }
    }

    private fun formatarMm(valor: Float): String {
        val simbolos = java.text.DecimalFormatSymbols.getInstance(resources.configuration.locales[0])
        return java.text.DecimalFormat("0.##", simbolos).format(valor.toDouble())
    }

    private fun EditText.medida(reserva: Float, min: Float, max: Float): Float? {
        if (!isEnabled) return reserva
        val numero = buildString {
            this@medida.text.toString().trim().forEach { c ->
                val digito = Character.digit(c, 10)
                when {
                    digito >= 0 -> append(digito)
                    c == ',' || c == '\u066b' -> append('.')
                    else -> append(c)
                }
            }
        }.toFloatOrNull()
        if (numero != null && numero in min..max) return numero
        error = getString(R.string.prot_inicio_medidas_invalidas, formatarMm(min), formatarMm(max))
        requestFocus()
        return null
    }

    /**
     * Qual equipe assina a ficha deste protocolo.
     *
     * NAO GRAVA A CADA TOQUE: a escolha entra em `atual` e vai a disco com o
     * botao Salvar, junto do nome. Gravar aqui deixaria o protocolo com uma
     * equipe nova mesmo se o usuario cancelasse a edicao inteira.
     *
     * Com uma equipe so, o seletor mostra uma linha — a rotina de sempre, sem
     * decisao nova para quem tem uma clinica.
     */
    private fun montarSeletorRubricario() {
        val sp = findViewById<android.widget.Spinner>(R.id.spProtRubricario)
        val blocos = com.radioterapia.ai.rubricario.RubricarioStore(this).listarBlocos()
        sp.adapter = android.widget.ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item, blocos.map { it.nome })
        sp.setSelection(
            blocos.indexOfFirst { it.id == atual.rubricarioId }.coerceAtLeast(0))
        sp.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(pai: android.widget.AdapterView<*>?, v: View?,
                                        pos: Int, id: Long) {
                atual = atual.copy(
                    rubricarioId = blocos.getOrNull(pos)?.id ?: return)
            }
            override fun onNothingSelected(pai: android.widget.AdapterView<*>?) {}
        }
    }

    /**
     * Grava JÁ uma mudança que mora em disco — as páginas, a miniatura —,
     * aplicada sobre a versão GRAVADA do protocolo, e a repete em `atual`.
     *
     * Páginas e miniatura são arquivos na pasta do protocolo: deixar a
     * referência só na memória até Salvar produziria arquivo órfão se a tela
     * fosse abandonada. Nome, equipe e escolha de abertura esperam o Salvar.
     */
    private fun gravarJa(mudanca: (ProtocoloStore.Protocolo) -> ProtocoloStore.Protocolo): Boolean {
        val gravado = store.obter(atual.id) ?: atual.copy(
            modeloInicial = ModeloFichaInicial.PADRAO, ajustesIniciais = emptyMap())
        if (!store.salvar(mudanca(gravado))) return false
        atual = mudanca(atual)
        return true
    }

    private fun avisarFalhaAoGravar() {
        Toast.makeText(this, R.string.export_zip_fail, Toast.LENGTH_LONG).show()
    }

    // ---------------------------------------------------------------- miniatura

    private val escolherMiniatura = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val idProt = atual.id
        CoroutineScope(Dispatchers.Main).launch {
            val nome = withContext(Dispatchers.IO) {
                try {
                    val destino = File(store.pastaDe(idProt), "miniatura.png")
                    contentResolver.openInputStream(uri)?.use { ent ->
                        destino.outputStream().use { ent.copyTo(it) }
                    }
                    if (destino.exists() && destino.length() > 0) destino.name else null
                } catch (_: Exception) { null }
            }
            if (isFinishing || isDestroyed) return@launch
            if (nome == null) {
                Toast.makeText(this@ProtocoloActivity, R.string.gallery_fail,
                    Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (!gravarJa { it.copy(miniatura = nome) }) avisarFalhaAoGravar()
            desenharMiniatura()
        }
    }

    private fun desenharMiniatura() {
        val arq = store.arquivoMiniatura(atual)
        if (arq == null) { imgMini.setImageResource(R.drawable.bg_sem_foto); return }
        // Mesma razao do ProtocoloStore.bitmapMiniatura: decodeFile ignora a
        // orientacao do EXIF e devolve deitada a foto tirada em pe.
        val bmp = try {
            com.radioterapia.ai.util.ImagemUtils.decodificarComExif(arq, 640)
        } catch (_: Throwable) { null }
        // decodeFile devolve null para arquivo corrompido SEM lançar nada: sem
        // esta checagem a miniatura ficaria em branco e pareceria não escolhida.
        if (bmp != null) imgMini.setImageBitmap(bmp)
        else imgMini.setImageResource(R.drawable.bg_sem_foto)
    }

    // ---------------------------------------------------------------- páginas

    private val escolherPdf = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) receberPdf(uri, inicial = false)
    }

    private val escolherPdfInicial = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) receberPdf(uri, inicial = true)
    }

    private fun abrirSeletorPdf(
        launcher: androidx.activity.result.ActivityResultLauncher<Array<String>>
    ): Boolean = try {
        launcher.launch(arrayOf("application/pdf"))
        true
    } catch (_: Exception) {
        Toast.makeText(this, R.string.prot_sem_seletor, Toast.LENGTH_SHORT).show()
        false
    }

    private fun receberPdf(uri: android.net.Uri, inicial: Boolean) {
        val idProt = atual.id
        CoroutineScope(Dispatchers.Main).launch {
            val copia = withContext(Dispatchers.IO) {
                val nome = copiarPdf(uri, idProt, if (inicial) "inicio" else "pag")
                // O nome do PDF já vem sugerido pelo do arquivo: o caso comum
                // não custa toque nenhum, e a calibração, que abre em seguida,
                // permite trocá-lo.
                if (nome == null) null
                else nome to ProtocoloStore.rotuloDeArquivo(nomeExibido(uri))
            }
            if (isFinishing || isDestroyed) {
                copia?.let { store.excluirArquivo(idProt, it.first) }
                return@launch
            }
            if (copia == null) {
                Toast.makeText(this@ProtocoloActivity, R.string.prot_pdf_ilegivel,
                    Toast.LENGTH_LONG).show()
                return@launch
            }
            val (nome, rotulo) = copia
            val cfg = com.radioterapia.ai.AppConfig(this@ProtocoloActivity)
            val nova = ProtocoloStore.Pagina(
                arquivo = nome,
                etqWmm = cfg.pdfEtiquetaLarguraMm.toFloat(),
                etqHmm = cfg.pdfEtiquetaAlturaMm.toFloat(),
                nome = rotulo)
            if (!gravarPaginas(inicial) { it + nova }) {
                store.excluirArquivo(idProt, nome)
                avisarFalhaAoGravar()
                return@launch
            }
            desenharPaginas()
            // Abre a calibração na hora: o PDF acabou de entrar e ninguém sabe
            // ainda onde os boxes caíram na página dele.
            calibrar(nova, inicial)
        }
    }

    private val escolherVerso = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        val frente = frenteAguardandoVerso
        val inicial = frenteInicialAguardandoVerso
        frenteAguardandoVerso = ""
        frenteInicialAguardandoVerso = false
        if (uri == null || frente.isBlank()) return@registerForActivityResult
        val idProt = atual.id
        CoroutineScope(Dispatchers.Main).launch {
            val nome = withContext(Dispatchers.IO) { copiarPdf(uri, idProt, "verso") }
            if (isFinishing || isDestroyed) {
                nome?.let { store.excluirArquivo(idProt, it) }
                return@launch
            }
            if (nome == null) {
                Toast.makeText(this@ProtocoloActivity, R.string.prot_pdf_ilegivel,
                    Toast.LENGTH_LONG).show()
                return@launch
            }
            val anterior = store.obter(idProt)?.let { paginas(it, inicial) }
                ?.firstOrNull { it.arquivo == frente }
            if (anterior == null || !gravarPaginas(inicial) { paginas ->
                    paginas.map { if (it.arquivo == frente) it.copy(verso = nome) else it }
                }) {
                store.excluirArquivo(idProt, nome)
                avisarFalhaAoGravar()
                return@launch
            }
            excluirPdfSemUso(anterior.verso)
            desenharPaginas()
            // NÃO abre a calibração: o verso sai sem etiqueta e sem logotipo
            // até alguém ligá-los, em Calibrar > Verso, e abrir a tela aqui
            // custaria um toque a todo serviço que não quer nada no verso.
            Toast.makeText(this@ProtocoloActivity, R.string.prot_verso_add,
                Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmarRemoverVerso(pag: ProtocoloStore.Pagina, inicial: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(R.string.prot_verso_remover)
            .setMessage(R.string.prot_verso_remover_q)
            .setPositiveButton(R.string.rub_excluir) { _, _ ->
                // A lista vai a disco ANTES de o arquivo sair: se gravar
                // falhar, a página continua apontando para um verso que existe.
                if (gravarPaginas(inicial) { paginas ->
                        paginas.map { if (it.arquivo == pag.arquivo) it.semVerso() else it }
                    }) {
                    excluirPdfSemUso(pag.verso)
                    desenharPaginas()
                } else avisarFalhaAoGravar()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun copiarPdf(uri: android.net.Uri, idProt: String, prefixo: String): String? {
        val nome = "${prefixo}_${java.util.UUID.randomUUID()}.pdf"
        // Confere que é PDF legível ANTES de aceitar. Um arquivo protegido por
        // senha ou corrompido só falharia na hora de imprimir a ficha de um
        // paciente, que é o pior momento possível para descobrir.
        val legivel = try {
            val destino = File(store.pastaDe(idProt), nome)
            contentResolver.openInputStream(uri)?.use { ent ->
                destino.outputStream().use { ent.copyTo(it) }
            }
            destino.length() > 0 && com.radioterapia.ai.pdf.PdfPaginas.contar(destino) > 0
        } catch (_: Exception) {
            false
        }
        if (legivel) return nome
        store.excluirArquivo(idProt, nome)
        return null
    }

    private fun paginas(protocolo: ProtocoloStore.Protocolo, inicial: Boolean) =
        if (inicial) protocolo.paginasIniciais else protocolo.paginas

    private fun gravarPaginas(
        inicial: Boolean,
        mudar: (List<ProtocoloStore.Pagina>) -> List<ProtocoloStore.Pagina>
    ): Boolean = gravarJa { protocolo ->
        if (inicial) protocolo.copy(paginasIniciais = mudar(protocolo.paginasIniciais))
        else protocolo.copy(paginas = mudar(protocolo.paginas))
    }

    private fun temPdf(inicial: Boolean): Boolean =
        paginas(atual, inicial).any { store.arquivoPagina(atual, it) != null }

    private fun excluirPdfSemUso(nome: String) {
        if (nome.isNotBlank() && nome !in atual.arquivosReferenciados()) {
            store.excluirArquivo(atual.id, nome)
        }
    }

    /**
     * Nome do arquivo como o provedor de documentos o mostra ("Termo.pdf").
     * Consulta local ao provedor, sem rede; `null` quando ele não informa,
     * e aí o PDF entra sem rótulo.
     */
    private fun nomeExibido(uri: android.net.Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME),
            null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }
    } catch (_: Exception) { null }

    /**
     * Volta da calibração: as páginas são relidas do disco, onde a calibração
     * gravou. Só as páginas — o nome e a equipe escolhidos aqui e ainda não
     * salvos continuam valendo.
     */
    private val editarPagina = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) {
        atual = store.obter(atual.id)?.let {
            atual.copy(paginas = it.paginas, paginasIniciais = it.paginasIniciais)
        } ?: atual
        desenharPaginas()
    }

    private fun calibrar(pag: ProtocoloStore.Pagina, inicial: Boolean) {
        ProtocoloPaginaActivity.abrir(this, editarPagina, atual.id, pag.arquivo, inicial)
    }

    /**
     * Uma linha por PDF: setas de ordem, nome e resumo, Calibrar, Verso e
     * Excluir.
     *
     * As setas vêm no INÍCIO da linha. A da ponta fica INVISIBLE, e não GONE,
     * para o nome começar na mesma coluna em todas as linhas. Não há
     * confirmação: cada toque se desfaz com a seta oposta.
     */
    private fun desenharPaginas() {
        desenharSecao(listaIniciais, inicial = true)
        desenharSecao(lista, inicial = false)
    }

    private fun desenharSecao(lista: LinearLayout, inicial: Boolean) {
        lista.removeAllViews()
        val paginas = paginas(atual, inicial)
        if (paginas.isEmpty()) {
            lista.addView(TextView(this).apply {
                setText(if (inicial) R.string.prot_inicio_sem_pdf else R.string.prot_sem_paginas)
                setTextColor(cor(R.color.text_secondary))
                textSize = 13f
                setPadding(0, dp(8), 0, dp(8))
            })
            return
        }
        val ultima = paginas.lastIndex
        paginas.forEachIndexed { i, pag ->
            val linha = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }
            linha.addView(botaoSeta(R.string.seta_cima, R.string.prot_mover_cima, i > 0) {
                moverPagina(i, -1, inicial)
            })
            linha.addView(botaoSeta(R.string.seta_baixo, R.string.prot_mover_baixo, i < ultima) {
                moverPagina(i, +1, inicial)
            })
            linha.addView(colunaDoPdf(i, pag, inicial))
            linha.addView(Button(this).apply {
                setText(R.string.prot_calibrar)
                textSize = 12f
                setOnClickListener { calibrar(pag, inicial) }
            })
            linha.addView(Button(this).apply {
                setText(if (pag.verso.isNotBlank()) R.string.prot_verso_remover
                        else R.string.prot_verso_add)
                textSize = 12f
                setOnClickListener {
                    if (pag.verso.isNotBlank()) confirmarRemoverVerso(pag, inicial)
                    else {
                        frenteAguardandoVerso = pag.arquivo
                        frenteInicialAguardandoVerso = inicial
                        if (!abrirSeletorPdf(escolherVerso)) {
                            frenteAguardandoVerso = ""
                            frenteInicialAguardandoVerso = false
                        }
                    }
                }
            })
            linha.addView(Button(this).apply {
                setText(R.string.rub_excluir)
                textSize = 12f
                setOnClickListener { confirmarExcluirPagina(pag, inicial) }
            })
            lista.addView(linha)
        }
    }

    /**
     * Nome do PDF em negrito e, embaixo, o resumo de sempre ("1. PDF com 2
     * página(s)"). Sem nome, só o resumo, numa linha de 14sp. Tocar no texto
     * abre a calibração, como o botão Calibrar: é lá que o nome se edita.
     *
     * As duas linhas somam menos que a altura dos botões, então a linha da
     * lista não cresce com o nome.
     */
    private fun colunaDoPdf(i: Int, pag: ProtocoloStore.Pagina, inicial: Boolean): LinearLayout {
        val n = folhasDe(pag)
        val resumo = if (pag.verso.isNotBlank())
            getString(R.string.prot_pagina_item_verso, i + 1, n)
        else getString(R.string.prot_pagina_item, i + 1, n)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            // O fundo de toque ANTES do padding: trocar o fundo pode
            // redefinir o padding da view.
            val toque = TypedValue()
            if (this@ProtocoloActivity.theme.resolveAttribute(
                    android.R.attr.selectableItemBackground, toque, true)) {
                setBackgroundResource(toque.resourceId)
            }
            setPadding(dp(8), 0, dp(8), 0)
            minimumHeight = dp(48)
            setOnClickListener { calibrar(pag, inicial) }
        }
        if (pag.nome.isNotBlank()) {
            col.addView(TextView(this).apply {
                text = pag.nome
                setTypeface(null, Typeface.BOLD)
                setTextColor(cor(R.color.text_primary))
                textSize = 14f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            col.addView(TextView(this).apply {
                text = resumo
                setTextColor(cor(R.color.text_secondary))
                textSize = 12f
            })
        } else {
            col.addView(TextView(this).apply {
                text = resumo
                setTextColor(cor(R.color.text_primary))
                textSize = 14f
            })
        }
        if (!inicial && (pag.iniciarNaFrente || pag.brancoAntes)) {
            col.addView(TextView(this).apply {
                setText(if (pag.brancoAntes) R.string.prot_previa_branca else R.string.prot_previa_frente)
                setTextColor(cor(R.color.brand_primary))
                textSize = 12f
            })
        }
        return col
    }

    /**
     * Seta de reordenar, com largura FIXA de 48dp nos LayoutParams.
     *
     * GUARDA: o Button do framework lê o minWidth duas vezes, no View e no
     * TextView, e com WRAP_CONTENT ficaria com os 88dp do estilo mesmo com um
     * dos dois zerado. A largura exata nos LayoutParams vence os dois. Sem
     * ação, a seta fica INVISIBLE: ocupa a vaga e mantém a coluna do nome
     * alinhada entre as linhas.
     */
    private fun botaoSeta(@StringRes glifo: Int, @StringRes descricao: Int,
                          ativa: Boolean, aoTocar: () -> Unit): Button =
        Button(this).apply {
            setText(glifo)
            contentDescription = getString(descricao)
            textSize = 14f
            minWidth = 0
            minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(
                dp(48), LinearLayout.LayoutParams.WRAP_CONTENT)
            visibility = if (ativa) View.VISIBLE else View.INVISIBLE
            if (ativa) setOnClickListener { aoTocar() }
        }

    /**
     * Troca o PDF [i] com o vizinho e grava na hora. A ordem da lista é a
     * ordem em que as páginas saem impressas, e o rodapé conta as páginas
     * nessa mesma ordem.
     */
    private fun moverPagina(i: Int, delta: Int, inicial: Boolean) {
        if (gravarPaginas(inicial) { ProtocoloStore.moverItem(it, i, delta) }) desenharPaginas()
        else avisarFalhaAoGravar()
    }

    private fun folhasDe(pag: ProtocoloStore.Pagina): Int =
        folhasPorArquivo.getOrPut(pag.arquivo) {
            store.arquivoPagina(atual, pag)
                ?.let { com.radioterapia.ai.pdf.PdfPaginas.contar(it) } ?: 0
        }

    private fun cor(id: Int): Int = androidx.core.content.ContextCompat.getColor(this, id)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun confirmarExcluirPagina(pag: ProtocoloStore.Pagina, inicial: Boolean) {
        val gravado = store.obter(atual.id) ?: return
        val modeloComPdf = if (inicial) ModeloFichaInicial.PDF_PROPRIO else ModeloFichaInicial.NENHUM
        if (gravado.modeloInicial == modeloComPdf && paginas(gravado, inicial).none {
                it.arquivo != pag.arquivo && store.arquivoPagina(gravado, it) != null
            }) {
            Toast.makeText(this, R.string.prot_inicio_ult_pag, Toast.LENGTH_LONG).show()
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.prot_excluir_pagina_q)
            .setPositiveButton(R.string.rub_excluir) { _, _ ->
                // A lista vai a disco ANTES de os arquivos saírem: se gravar
                // falhar, a página continua apontando para um PDF que existe.
                if (!gravarPaginas(inicial) { paginas -> paginas.filter { it.arquivo != pag.arquivo } }) {
                    avisarFalhaAoGravar()
                    return@setPositiveButton
                }
                // A exclusao passa pelo store, que confere o caminho canonico
                // contra a pasta do protocolo: o nome da pagina vem do
                // lista.json, que pode ter chegado num pacote.
                excluirPdfSemUso(pag.arquivo)
                // O verso sai junto: sem isto o PDF dele ficaria na pasta do
                // protocolo sem nada apontando para ele, e viajaria na
                // exportacao como peso morto.
                excluirPdfSemUso(pag.verso)
                folhasPorArquivo.remove(pag.arquivo)
                desenharPaginas()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    companion object {
        const val EXTRA_ID = "prot_id"
        private const val ESTADO_ID = "estado_prot_id"
        private const val ESTADO_VERSO = "estado_frente_verso"
        private const val ESTADO_VERSO_INICIAL = "estado_verso_inicial"
        private const val ESTADO_ABERTURA = "estado_abertura"
        private const val ETQ_LARGURA_MIN_MM = 16f
        private const val ETQ_ALTURA_MIN_MM = 9f
        private const val LOGO_LARGURA_MAX_MM = 53f
        private const val LOGO_ALTURA_MAX_MM = 15f

        fun abrir(origem: Activity,
                  launcher: androidx.activity.result.ActivityResultLauncher<Intent>,
                  id: String? = null) {
            launcher.launch(Intent(origem, ProtocoloActivity::class.java).apply {
                if (id != null) putExtra(EXTRA_ID, id)
            })
        }
    }
}
