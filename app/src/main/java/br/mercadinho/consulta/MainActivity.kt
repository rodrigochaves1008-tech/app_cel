package br.mercadinho.consulta

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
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
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Consulta 300/ no celular: lê o código com a câmera e pergunta ao servidor do PC, pelo Wi-Fi,
 * a MESMA consulta que a tela do orçamento usa (GET /api/orc/consulta?codigo=...).
 * Só lê: não mexe em nada no PC.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val SERVIDOR_PADRAO = "http://192.168.0.171:5001"
        const val PEDIDO_CAMERA = 10
        const val MESMO_CODIGO_MS = 3000L        // o mesmo código lido de novo dentro de 3 s é ignorado
    }

    private lateinit var camera: PreviewView
    private lateinit var status: TextView
    private lateinit var resultado: LinearLayout
    private lateinit var digitar: EditText

    private var cam: Camera? = null
    private var lanternaLigada = false
    private lateinit var leitor: BarcodeScanner
    private val analise: ExecutorService = Executors.newSingleThreadExecutor()
    private val rede: ExecutorService = Executors.newSingleThreadExecutor()
    private val consultando = AtomicBoolean(false)
    private var ultimoCodigo = ""
    private var ultimoQuando = 0L
    private var bipe: ToneGenerator? = null

    private val brl = NumberFormat.getCurrencyInstance(Locale("pt", "BR"))
    private val num = NumberFormat.getNumberInstance(Locale("pt", "BR")).apply { maximumFractionDigits = 3 }

    private val prefs by lazy { getSharedPreferences("consulta", MODE_PRIVATE) }
    private var servidor: String
        get() = prefs.getString("servidor", SERVIDOR_PADRAO) ?: SERVIDOR_PADRAO
        set(v) = prefs.edit().putString("servidor", v).apply()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.tela)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        camera = findViewById(R.id.camera)
        status = findViewById(R.id.status)
        resultado = findViewById(R.id.resultado)
        digitar = findViewById(R.id.digitar)

        leitor = BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder().setBarcodeFormats(
                Barcode.FORMAT_EAN_13, Barcode.FORMAT_EAN_8, Barcode.FORMAT_UPC_A,
                Barcode.FORMAT_UPC_E, Barcode.FORMAT_CODE_128, Barcode.FORMAT_ITF
            ).build()
        )
        bipe = try { ToneGenerator(AudioManager.STREAM_MUSIC, 90) } catch (e: Exception) { null }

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
            // tocar na imagem = focar ali
            camera.setOnTouchListener { v, ev ->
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
        val entrada = InputImage.fromMediaImage(media, img.imageInfo.rotationDegrees)
        leitor.process(entrada)
            .addOnSuccessListener { codigos ->
                val c = codigos.firstNotNullOfOrNull { it.rawValue?.filter(Char::isDigit)?.takeIf { d -> d.length >= 6 } }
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
        val d = digitar.text.toString().filter(Char::isDigit)
        digitar.setText("")
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(digitar.windowToken, 0)
        if (d.isNotEmpty()) { ultimoCodigo = d; ultimoQuando = SystemClock.elapsedRealtime(); consultar(d) }
    }

    // ---------- consulta no servidor do PC (só leitura) ----------

    private fun consultar(codigo: String) {
        if (!consultando.compareAndSet(false, true)) return
        aviso("Consultando $codigo…", "#222222")
        val base = servidor.trimEnd('/')
        rede.execute {
            var resposta: Pair<Int, String>? = null
            var falha: String? = null
            try {
                val url = URL("$base/api/orc/consulta?codigo=" + URLEncoder.encode(codigo, "UTF-8"))
                val con = url.openConnection() as HttpURLConnection
                con.connectTimeout = 3000
                con.readTimeout = 6000
                val st = con.responseCode
                val corpo = (if (st < 400) con.inputStream else con.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                con.disconnect()
                resposta = st to corpo
            } catch (e: Exception) {
                falha = e.javaClass.simpleName
            }
            runOnUiThread {
                consultando.set(false)
                val r = resposta
                when {
                    r == null -> {
                        som(false)
                        aviso("SEM CONEXÃO COM O SERVIDOR ($falha)\nConfira se o celular está no Wi-Fi da loja", "#C05000")
                    }
                    r.first == 200 -> try { mostrar(JSONObject(r.second)); som(true) }
                                      catch (e: Exception) { som(false); aviso("Resposta estranha do servidor", "#AA0000") }
                    r.first == 404 -> {
                        som(false)
                        resultado.visibility = View.INVISIBLE
                        aviso("PRODUTO NÃO ENCONTRADO\ncódigo $codigo", "#C00000")
                    }
                    else -> {
                        som(false)
                        val msg = try { JSONObject(r.second).optString("erro") } catch (e: Exception) { "" }
                        aviso("Erro ${r.first}: ${msg.ifEmpty { "servidor não respondeu certo" }}", "#AA0000")
                    }
                }
            }
        }
    }

    private fun mostrar(p: JSONObject) {
        fun d(k: String): Double? = if (p.isNull(k) || !p.has(k)) null else p.optDouble(k).takeIf { !it.isNaN() }

        val preco = d("preco")
        val precoSistema = d("preco_sistema")
        val custo = d("custo_reposicao")
        val medio = d("custo_medio")
        val estoque = d("estoque") ?: 0.0
        val fator = d("fator") ?: 1.0
        val etiqueta = d("valor_etiqueta")
        val vendaMedia = d("venda_media_mensal")
        val un = if (p.optBoolean("pesavel")) "kg" else p.optString("unidade", "UN").ifEmpty { "UN" }.lowercase()

        findViewById<TextView>(R.id.nome).text = p.optString("descricao")
        findViewById<TextView>(R.id.cod).text = "cód ${p.optString("codigo")} · interno ${p.optString("procod")}"
        findViewById<TextView>(R.id.precoTitulo).text = if (precoSistema != null) "PREÇO ORÇAMENTO" else "PREÇO"
        findViewById<TextView>(R.id.preco).text = preco?.let { brl.format(it) } ?: "—"
        findViewById<TextView>(R.id.precoObs).text =
            if (precoSistema != null) "sistema ${brl.format(precoSistema)}" else "por $un"

        val est = findViewById<TextView>(R.id.estoque)
        est.text = "${num.format(estoque)} $un"
        est.setTextColor(if (estoque <= 0) Color.parseColor("#FF4040") else Color.WHITE)

        // custo discreto: só "c." e o número, sem "R$"
        findViewById<TextView>(R.id.custo).text = "c. " + (custo?.let { semRS(it) } ?: "—")
        findViewById<TextView>(R.id.medio).text = medio?.let { "m. " + semRS(it) } ?: ""

        val extras = mutableListOf<String>()
        if (fator > 1 && preco != null) extras += "Código de caixa com ${num.format(fator)}: a caixa sai por ${brl.format(preco * fator)}"
        if (etiqueta != null) extras += "Etiqueta da balança: ${brl.format(etiqueta)}"
        if (preco != null && custo != null && custo > 0) extras += "Margem em cima do custo: ${Math.round((preco - custo) / custo * 100)}%"
        if (vendaMedia != null && vendaMedia > 0) extras += "Venda média: ${num.format(Math.round(vendaMedia))} por mês"
        extras += p.optString("fonte")
        findViewById<TextView>(R.id.extras).text = extras.joinToString("\n")

        resultado.visibility = View.VISIBLE
        aviso("✔ ${p.optString("codigo")}", "#006A20")
    }

    private fun semRS(v: Double) = brl.format(v).replace("R$", "").trim()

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
            }
            .setNeutralButton("Padrão") { _, _ -> servidor = SERVIDOR_PADRAO }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        analise.shutdown()
        rede.shutdown()
        leitor.close()
        bipe?.release()
    }
}
