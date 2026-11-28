package br.mercadinho.consulta

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Size
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Consulta 300/ no celular.
 * - Lê o código com o leitor da Google (direto na câmera, sem navegador: não trava).
 * - Pergunta ao servidor do PC, pelo Wi-Fi, a MESMA consulta da tela do orçamento (/api/orc/consulta): dados ao vivo.
 * - Se o PC não responder, mostra da cópia do catálogo guardada no celular (/api/dados), avisando de quando é.
 * - Só lê: não muda nada no PC.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val SERVIDOR_PADRAO = "http://192.168.0.171:5001"
        const val PEDIDO_CAMERA = 10
        const val MESMO_CODIGO_MS = 3000L            // o mesmo código lido de novo em 3 s é ignorado
        const val COPIA_VALE_MS = 60 * 60 * 1000L    // a cópia do catálogo é renovada de hora em hora
        const val MAX_HISTORICO = 15
    }

    private lateinit var camera: PreviewView
    private lateinit var status: TextView
    private lateinit var conexao: TextView
    private lateinit var resultado: LinearLayout
    private lateinit var lista: LinearLayout
    private lateinit var listaTitulo: TextView
    private lateinit var digitar: EditText

    private var cam: Camera? = null
    private var lanternaLigada = false
    private lateinit var leitor: BarcodeScanner
    private lateinit var catalogo: Catalogo
    private val analise: ExecutorService = Executors.newSingleThreadExecutor()
    private val rede: ExecutorService = Executors.newSingleThreadExecutor()       // consultas (rápidas)
    private val fundo: ExecutorService = Executors.newSingleThreadExecutor()      // cópia do catálogo e versão
    private val consultando = AtomicBoolean(false)
    private val baixandoCopia = AtomicBoolean(false)
    private val principal = Handler(Looper.getMainLooper())
    private var ultimoCodigo = ""
    private var ultimoQuando = 0L
    private var bipe: ToneGenerator? = null

    private class Lido(val codigo: String, val nome: String, val preco: Double?, val estoque: Double?)
    private val historico = ArrayList<Lido>()

    private val brl = NumberFormat.getCurrencyInstance(Locale("pt", "BR"))
    private val num = NumberFormat.getNumberInstance(Locale("pt", "BR")).apply { maximumFractionDigits = 3 }
    private val hora = SimpleDateFormat("dd/MM HH:mm", Locale("pt", "BR"))

    private val prefs by lazy { getSharedPreferences("consulta", MODE_PRIVATE) }
    private var servidor: String
        get() = prefs.getString("servidor", SERVIDOR_PADRAO) ?: SERVIDOR_PADRAO
        set(v) = prefs.edit().putString("servidor", v).apply()
    private val base get() = servidor.trimEnd('/')

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.tela)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        camera = findViewById(R.id.camera)
        status = findViewById(R.id.status)
        conexao = findViewById(R.id.conexao)
        resultado = findViewById(R.id.resultado)
        lista = findViewById(R.id.lista)
        listaTitulo = findViewById(R.id.listaTitulo)
        digitar = findViewById(R.id.digitar)

        leitor = BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder().setBarcodeFormats(
                Barcode.FORMAT_EAN_13, Barcode.FORMAT_EAN_8, Barcode.FORMAT_UPC_A,
                Barcode.FORMAT_UPC_E, Barcode.FORMAT_CODE_128, Barcode.FORMAT_ITF
            ).build()
        )
        bipe = try { ToneGenerator(AudioManager.STREAM_MUSIC, 90) } catch (e: Exception) { null }
        catalogo = Catalogo(this)
        fundo.execute { catalogo.carregarDoCelular(); runOnUiThread { mostrarConexao(null) } }

        findViewById<TextView>(R.id.lanterna).setOnClickListener {
            lanternaLigada = !lanternaLigada
            cam?.cameraControl?.enableTorch(lanternaLigada)
        }
        findViewById<TextView>(R.id.servidor).setOnClickListener { trocarServidor() }
        findViewById<Button>(R.id.buscar).setOnClickListener { buscarDigitado() }
        digitar.setOnEditorActionListener { _, acao, _ ->
            if (acao == EditorInfo.IME_ACTION_SEARCH || acao == EditorInfo.IME_ACTION_DONE) { buscarDigitado(); true } else false
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            ligarCamera()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), PEDIDO_CAMERA)
        }
        verificarVersao()
    }

    override fun onResume() {
        super.onResume()
        testarServidor()
        principal.postDelayed(renovar, 2000)
    }

    override fun onPause() {
        super.onPause()
        principal.removeCallbacks(renovar)
        if (lanternaLigada) { lanternaLigada = false; cam?.cameraControl?.enableTorch(false) }
    }

    /** de 10 em 10 min confere se a cópia passou de 1 hora; se passou, baixa outra em segundo plano */
    private val renovar = object : Runnable {
        override fun run() {
            if (catalogo.vazio || System.currentTimeMillis() - catalogo.baixadoEm > COPIA_VALE_MS) baixarCopia()
            principal.postDelayed(this, 10 * 60 * 1000L)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PEDIDO_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) ligarCamera()
            else aviso("Sem a câmera, só dá para digitar o código.", "#AA5500")
        }
    }

    // ---------- câmera + leitor da Google ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun ligarCamera() {
        val futuro = ProcessCameraProvider.getInstance(this)
        futuro.addListener({
            val provedor = futuro.get()
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(camera.surfaceProvider) }
            val resolucao = ResolutionSelector.Builder()
                .setResolutionStrategy(ResolutionStrategy(Size(1280, 720),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                .build()
            val analisador = ImageAnalysis.Builder()
                .setResolutionSelector(resolucao)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)  // nunca acumula fila: não trava
                .build()
            analisador.setAnalyzer(analise) { img -> ler(img) }
            try {
                provedor.unbindAll()
                cam = provedor.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analisador)
            } catch (e: Exception) {
                aviso("Não abriu a câmera: ${e.message}", "#AA0000")
            }
            camera.setOnTouchListener { v, ev ->           // tocar na imagem = focar ali
                if (ev.action == MotionEvent.ACTION_UP) {
                    val ponto = camera.meteringPointFactory.createPoint(ev.x, ev.y)
                    cam?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(ponto).build())
                    v.performClick()
                }
                true
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun ler(img: ImageProxy) {
        val media = img.image
        if (media == null || consultando.get()) { img.close(); return }
        val giro = img.imageInfo.rotationDegrees
        val larg = if (giro % 180 == 0) img.width else img.height
        val alt = if (giro % 180 == 0) img.height else img.width
        leitor.process(InputImage.fromMediaImage(media, giro))
            .addOnSuccessListener { codigos ->
                // vários códigos na imagem (prateleira): vale o mais perto do meio (da linha vermelha)
                val c = codigos
                    .filter { b -> val d = b.rawValue?.filter(Char::isDigit) ?: ""; d.length >= 6 && (b.format != Barcode.FORMAT_ITF || d.length == 14) }
                    .minByOrNull { b ->
                        val r = b.boundingBox
                        if (r == null) Float.MAX_VALUE
                        else { val dx = r.exactCenterX() - larg / 2f; val dy = r.exactCenterY() - alt / 2f; dx * dx + dy * dy }
                    }
                    ?.rawValue?.filter(Char::isDigit)
                if (c != null) runOnUiThread { lido(c) }
            }
            .addOnCompleteListener { img.close() }
    }

    private fun lido(codigo: String) {
        val agora = SystemClock.elapsedRealtime()
        if (codigo == ultimoCodigo && agora - ultimoQuando < MESMO_CODIGO_MS) return
        ultimoCodigo = codigo
        ultimoQuando = agora
        consultar(codigo)
    }

    private fun buscarDigitado() {
        val t = digitar.text.toString().trim()
        digitar.setText("")
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(digitar.windowToken, 0)
        if (t.isEmpty()) return
        if (t.any(Char::isLetter)) buscarNome(t)
        else t.filter(Char::isDigit).takeIf { it.isNotEmpty() }?.let { ultimoCodigo = it; ultimoQuando = SystemClock.elapsedRealtime(); consultar(it) }
    }

    // ---------- consulta (ao vivo no PC; se não der, cópia do celular) ----------

    private fun pedir(caminho: String, conectar: Int = 1500, ler: Int = 5000): Pair<Int, String> {
        val con = URL(base + caminho).openConnection() as HttpURLConnection
        con.connectTimeout = conectar
        con.readTimeout = ler
        try {
            val st = con.responseCode
            val corpo = (if (st < 400) con.inputStream else con.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return st to corpo
        } finally { con.disconnect() }
    }

    private fun consultar(codigo: String) {
        if (!consultando.compareAndSet(false, true)) return
        aviso("Consultando $codigo…", "#222222")
        rede.execute {
            val r = try { pedir("/api/orc/consulta?codigo=" + URLEncoder.encode(codigo, "UTF-8")) } catch (e: Exception) { null }
            runOnUiThread {
                consultando.set(false)
                when {
                    r == null -> semConexao(codigo)
                    r.first == 200 -> try {
                        mostrar(JSONObject(r.second), null); som(true); mostrarConexao(true)
                    } catch (e: Exception) { som(false); aviso("Resposta estranha do servidor", "#AA0000") }
                    r.first == 404 -> {
                        som(false); mostrarConexao(true)
                        resultado.visibility = View.GONE
                        aviso("PRODUTO NÃO ENCONTRADO\ncódigo $codigo", "#C00000")
                    }
                    else -> {                               // servidor com problema (ex.: catálogo ocupado): tenta a cópia
                        val msg = try { JSONObject(r.second).optString("erro") } catch (e: Exception) { "" }
                        semConexao(codigo, "Servidor: ${msg.ifEmpty { "erro ${r.first}" }}")
                    }
                }
            }
        }
    }

    private fun semConexao(codigo: String, motivo: String = "SEM CONEXÃO COM O PC") {
        mostrarConexao(false)
        val i = catalogo.achar(codigo)
        if (i != null) {
            mostrar(catalogo.comoConsulta(i, codigo), "⚠ CÓPIA de ${quando()} — $motivo")
            som(true)
            aviso("⚠ $motivo — mostrando a cópia de ${quando()}", "#C05000")
        } else {
            som(false)
            resultado.visibility = View.GONE
            aviso("$motivo\nConfira se o celular está no Wi-Fi da loja" +
                    if (catalogo.vazio) "" else "\n(código $codigo não está na cópia)", "#C05000")
        }
    }

    private fun quando(): String {
        val g = catalogo.geradoEm
        return if (g.length >= 16) "${g.substring(8, 10)}/${g.substring(5, 7)} ${g.substring(11, 16)}"
        else hora.format(Date(catalogo.baixadoEm))
    }

    private fun mostrar(p: JSONObject, copia: String?) {
        fun d(k: String): Double? = if (!p.has(k) || p.isNull(k)) null else p.optDouble(k).takeIf { !it.isNaN() }

        val preco = d("preco")
        val precoSistema = d("preco_sistema")
        val custo = d("custo_reposicao")
        val medio = d("custo_medio")
        val estoque = d("estoque") ?: 0.0
        val fator = d("fator") ?: 1.0
        val etiqueta = d("valor_etiqueta")
        val vendaMedia = d("venda_media_mensal")
        val un = if (p.optBoolean("pesavel")) "kg" else p.optString("unidade", "UN").ifEmpty { "UN" }.lowercase()
        val codigo = p.optString("codigo")

        findViewById<TextView>(R.id.nome).text = p.optString("descricao")
        findViewById<TextView>(R.id.cod).text = "cód $codigo · interno ${p.optString("procod")}"
        findViewById<TextView>(R.id.precoTitulo).text = if (precoSistema != null) "PREÇO ORÇAMENTO" else "PREÇO"
        findViewById<TextView>(R.id.preco).text = preco?.let { brl.format(it) } ?: "—"
        findViewById<TextView>(R.id.precoObs).text =
            if (precoSistema != null) "sistema ${brl.format(precoSistema)}" else "por $un"

        val est = findViewById<TextView>(R.id.estoque)
        est.text = "${num.format(estoque)} $un"
        est.setTextColor(if (estoque <= 0) Color.parseColor("#FF4040") else Color.WHITE)

        findViewById<TextView>(R.id.custo).text = "c. " + (custo?.let { semRS(it) } ?: "—")   // custo discreto
        findViewById<TextView>(R.id.medio).text = medio?.let { "m. " + semRS(it) } ?: ""

        val extras = mutableListOf<String>()
        if (copia != null) extras += copia
        if (fator > 1 && preco != null) extras += "Código de caixa com ${num.format(fator)}: a caixa sai por ${brl.format(preco * fator)}"
        if (copia != null && codigo.length == 14) extras += "Código de caixa? A quantidade da caixa só aparece com conexão."
        if (etiqueta != null) extras += "Etiqueta da balança: ${brl.format(etiqueta)}"
        if (preco != null && custo != null && custo > 0) extras += "Margem em cima do custo: ${Math.round((preco - custo) / custo * 100)}%"
        if (vendaMedia != null && vendaMedia > 0) extras += "Venda média: ${num.format(Math.round(vendaMedia))} por mês"
        if (copia == null) p.optString("fonte").takeIf { it.isNotEmpty() }?.let { extras += it }
        findViewById<TextView>(R.id.extras).text = extras.joinToString("\n")

        resultado.visibility = View.VISIBLE
        if (copia == null) aviso("✔ $codigo", "#006A20")
        findViewById<ScrollView>(R.id.rolar).scrollTo(0, 0)

        historico.removeAll { it.codigo == codigo }
        historico.add(0, Lido(codigo, p.optString("descricao"), preco, estoque))
        while (historico.size > MAX_HISTORICO) historico.removeAt(historico.size - 1)
        mostrarHistorico()
    }

    private fun semRS(v: Double) = brl.format(v).replace("R$", "").trim()

    // ---------- lista embaixo: últimas leituras / busca por nome ----------

    private fun linha(nome: String, preco: Double?, estoque: Double?, aoTocar: () -> Unit) {
        val t = TextView(this).apply {
            val est = estoque?.let { " · est. ${num.format(it)}" } ?: ""
            text = "$nome\n${preco?.let { brl.format(it) } ?: "—"}$est"
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(12, 14, 12, 14)
            setBackgroundColor(Color.parseColor("#151515"))
            setOnClickListener { aoTocar() }
        }
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.bottomMargin = 6
        lista.addView(t, lp)
    }

    private fun mostrarHistorico() {
        lista.removeAllViews()
        val outros = historico.drop(1)                   // o 1º é o que está na tela
        listaTitulo.visibility = if (outros.isEmpty()) View.GONE else View.VISIBLE
        listaTitulo.text = "ÚLTIMAS LEITURAS (toque para consultar de novo)"
        for (h in outros) linha(h.nome, h.preco, h.estoque) { ultimoCodigo = h.codigo; ultimoQuando = SystemClock.elapsedRealtime(); consultar(h.codigo) }
    }

    private class Achado(val nome: String, val preco: Double?, val estoque: Double?, val codigo: String)

    private fun buscarNome(texto: String) {
        aviso("Buscando \"$texto\"…", "#222222")
        rede.execute {
            var online = true
            val achados: List<Achado> = try {
                val r = pedir("/api/buscar?q=" + URLEncoder.encode(texto, "UTF-8"))
                if (r.first != 200) throw IllegalStateException()
                val arr = JSONObject(r.second).getJSONArray("resultados")
                (0 until arr.length()).map { arr.getJSONObject(it) }.map { o ->
                    val cod = o.optString("ean").ifEmpty { o.optString("id_interno").trimStart('0') }
                    Achado(o.optString("nome"), o.optDouble("preco_venda").takeIf { !it.isNaN() },
                        o.optDouble("estoque").takeIf { !it.isNaN() }, cod)
                }
            } catch (e: Exception) {
                online = false
                catalogo.buscar(texto).map { Achado(it.nome, it.preco, it.estoque, it.ean) }
            }
            runOnUiThread {
                mostrarConexao(online)
                resultado.visibility = View.GONE
                lista.removeAllViews()
                listaTitulo.visibility = View.VISIBLE
                listaTitulo.text = if (achados.isEmpty()) "NADA ACHADO PARA \"$texto\""
                    else "\"$texto\": ${achados.size} produto(s)" + (if (online) "" else " — da CÓPIA de ${quando()}") + " · toque para consultar"
                for (a in achados) linha(a.nome, a.preco, a.estoque) { ultimoCodigo = a.codigo; ultimoQuando = SystemClock.elapsedRealtime(); consultar(a.codigo) }
                if (achados.isEmpty()) { som(false); aviso("Nada achado", "#C00000") } else aviso("Toque no produto", "#222222")
            }
        }
    }

    // ---------- conexão, cópia do catálogo, versão nova ----------

    private fun testarServidor() {
        fundo.execute {
            val ok = try { pedir("/api/saude").first == 200 } catch (e: Exception) { false }
            runOnUiThread { mostrarConexao(ok) }
        }
    }

    private fun baixarCopia() {
        if (!baixandoCopia.compareAndSet(false, true)) return
        fundo.execute {
            val ok = catalogo.baixar(base)
            runOnUiThread { baixandoCopia.set(false); if (ok) mostrarConexao(true) }
        }
    }

    private var conectado: Boolean? = null
    private fun mostrarConexao(ok: Boolean?) {
        if (ok != null) conectado = ok
        val copia = if (catalogo.vazio) "sem cópia" else "cópia ${quando()}"
        when (conectado) {
            true -> { conexao.text = "● PC conectado · $copia"; conexao.setTextColor(Color.parseColor("#3CFF6E")) }
            false -> { conexao.text = "● SEM PC · $copia"; conexao.setTextColor(Color.parseColor("#FF9A30")) }
            null -> { conexao.text = "● ligando… · $copia"; conexao.setTextColor(Color.parseColor("#BBBBBB")) }
        }
    }

    /** procura uma montagem mais nova do app no GitHub (1 vez ao abrir); se houver, mostra a faixa amarela */
    private fun verificarVersao() {
        val repo = BuildConfig.REPO
        if (repo.isEmpty()) return
        fundo.execute {
            try {
                val con = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection
                con.connectTimeout = 4000; con.readTimeout = 6000
                con.setRequestProperty("User-Agent", "Consulta300")
                con.setRequestProperty("Accept", "application/vnd.github+json")
                val corpo = con.inputStream.bufferedReader().use { it.readText() }
                con.disconnect()
                val n = Regex("montagem (\\d+)").find(JSONObject(corpo).optString("name"))?.groupValues?.get(1)?.toInt() ?: return@execute
                if (n > BuildConfig.VERSION_CODE) runOnUiThread {
                    findViewById<TextView>(R.id.novaVersao).apply {
                        text = "⬇ Versão nova do app (nº $n). Toque aqui para baixar e instalar."
                        visibility = View.VISIBLE
                        setOnClickListener {
                            startActivity(Intent(Intent.ACTION_VIEW,
                                Uri.parse("https://github.com/$repo/releases/latest/download/Consulta300.apk")))
                        }
                    }
                }
            } catch (e: Exception) { }                     // sem internet: tenta na próxima vez
        }
    }

    // ---------- avisos ----------

    private fun aviso(texto: String, cor: String) {
        status.text = texto
        status.setBackgroundColor(Color.parseColor(cor))
    }

    private fun som(ok: Boolean) {
        try { bipe?.startTone(if (ok) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_SUP_ERROR, if (ok) 120 else 400) } catch (e: Exception) {}
        val vib = getSystemService(VIBRATOR_SERVICE) as? Vibrator ?: return
        val ms = if (ok) 60L else 300L
        if (Build.VERSION.SDK_INT >= 26) vib.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        else @Suppress("DEPRECATION") vib.vibrate(ms)
    }

    private fun trocarServidor() {
        val campo = EditText(this).apply { setText(servidor); setSingleLine() }
        AlertDialog.Builder(this)
            .setTitle("Endereço do servidor (PC)")
            .setMessage("Padrão: $SERVIDOR_PADRAO")
            .setView(campo)
            .setPositiveButton("Salvar") { _, _ ->
                val v = campo.text.toString().trim()
                servidor = if (v.startsWith("http")) v else "http://$v"
                Toast.makeText(this, "Salvo: $servidor", Toast.LENGTH_SHORT).show()
                testarServidor()
            }
            .setNeutralButton("Padrão") { _, _ -> servidor = SERVIDOR_PADRAO; testarServidor() }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        principal.removeCallbacksAndMessages(null)
        analise.shutdown(); rede.shutdown(); fundo.shutdown()
        leitor.close()
        bipe?.release()
    }
}
