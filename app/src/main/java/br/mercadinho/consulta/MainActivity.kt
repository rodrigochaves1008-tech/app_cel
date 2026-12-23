package br.mercadinho.consulta

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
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
import android.text.InputType
import android.util.Size
import android.view.Gravity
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
import androidx.activity.OnBackPressedCallback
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
import org.json.JSONArray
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
 * Consulta 300 — versão 2.0.
 * Abre SEMPRE na consulta (nome, preço de venda e estoque, sem senha). O botão ☰ leva às outras funções,
 * que pedem senha: consulta com custos, lista de saída, mudar preços e cadastro de produtos.
 * - Leitura: leitor da Google direto na câmera.
 * - Dados: a MESMA consulta do 300/ no PC (/api/orc/consulta), pelo Wi-Fi; sem PC, a cópia guardada no celular.
 * - Listas: guardadas no celular e mandadas ao recebedor do PC (porta 5002), que grava em app cel\listas\.
 * O app nunca escreve no SysPDV.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val SERVIDOR_PADRAO = "http://192.168.0.171:5001"
        const val SENHA = "1234"
        const val PEDIDO_CAMERA = 10
        const val MESMO_CODIGO_MS = 3000L            // o mesmo código lido de novo em 3 s é ignorado
        const val CONFIRMA_MS = 1000L                // a 2ª leitura igual tem que vir em até 1 s
        const val OPERACOES = "+−×÷"                 // teclas de conta da calculadora do preço
        const val MAX_PLAQUINHAS = 20               // o PC aceita até 20 de cada produto
        const val RECONECTAR_MS = 15 * 1000L         // "SEM PC" com o app na tela: testa de novo a cada 15 s
        const val TELA_ACESA_MS = 3 * 60 * 1000L      // sem uso por 3 min: a tela pode apagar (e a câmera desliga)
    }

    enum class Modo(val titulo: String, val cor: String, val senha: Boolean, val lista: Listas.Tipo?, val dica: String) {
        CONSULTA("Consulta (preço e estoque)", "#000000", false, null, "Aponte para o código de barras"),
        CUSTOS("Consulta com custos", "#7A0000", true, null, "Aponte para o código de barras"),
        SAIDA("Lista de saída", "#0B4FA8", false, Listas.Tipo.SAIDA, "Passe o produto e digite a quantidade"),
        PRECO("Mudar preços", "#6A1B9A", false, Listas.Tipo.PRECO, "Passe o produto e digite o preço novo"),
        CADASTRO("Cadastro de produtos", "#00695C", false, Listas.Tipo.CADASTRO, "Passe o código do produto novo"),
        PLAQUINHA("🏷 Imprimir plaquinha", "#8A4B00", false, null, "Passe o produto para imprimir a plaquinha")
    }

    private lateinit var camera: PreviewView
    private lateinit var status: TextView
    private lateinit var conexao: TextView
    private lateinit var faixaModo: TextView
    private lateinit var resultado: LinearLayout
    private lateinit var painelLista: LinearLayout
    private lateinit var listaItens: LinearLayout
    private lateinit var digitar: EditText

    private var modo = Modo.CONSULTA
    private var cam: Camera? = null
    private var lanternaLigada = false
    private lateinit var leitor: BarcodeScanner
    private lateinit var catalogo: Catalogo
    private lateinit var listas: Listas
    private val analise: ExecutorService = Executors.newSingleThreadExecutor()
    private val rede: ExecutorService = Executors.newSingleThreadExecutor()       // consultas e envios
    private val fundo: ExecutorService = Executors.newSingleThreadExecutor()      // cópia do catálogo e versão
    private val consultando = AtomicBoolean(false)
    private val baixandoCopia = AtomicBoolean(false)
    @Volatile private var pausado = false                                         // janelinha aberta: câmera não lê
    private var abertas = 0                                                       // quantas janelinhas abertas
    /** cadastro esperando o produto que JÁ EXISTE: (código novo, "associar" ou "caixa") */
    private var pendente: Pair<String, String>? = null
    /** no "mudar_para_caixa": como o código está cadastrado HOJE */
    private var pendenteAtual: JSONObject? = null
    private val principal = Handler(Looper.getMainLooper())
    private var ultimoCodigo = ""
    private var ultimoQuando = 0L
    /** leitura da câmera esperando confirmação: só vale quando 2 fotos seguidas dão o MESMO número */
    private var candidatoCodigo = ""
    private var candidatoQuando = 0L
    private var bipe: ToneGenerator? = null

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
        faixaModo = findViewById(R.id.faixaModo)
        resultado = findViewById(R.id.resultado)
        painelLista = findViewById(R.id.painelLista)
        listaItens = findViewById(R.id.listaItens)
        digitar = findViewById(R.id.digitar)

        leitor = BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder().setBarcodeFormats(
                Barcode.FORMAT_EAN_13, Barcode.FORMAT_EAN_8, Barcode.FORMAT_UPC_A,
                Barcode.FORMAT_UPC_E, Barcode.FORMAT_CODE_128, Barcode.FORMAT_ITF
            ).build()
        )
        bipe = try { ToneGenerator(AudioManager.STREAM_MUSIC, 90) } catch (e: Exception) { null }
        catalogo = Catalogo(this)
        listas = Listas(this)
        fundo.execute { catalogo.carregarDoCelular(); runOnUiThread { mostrarConexao(null) } }

        findViewById<TextView>(R.id.lanterna).setOnClickListener {
            lanternaLigada = !lanternaLigada
            cam?.cameraControl?.enableTorch(lanternaLigada)
        }
        findViewById<TextView>(R.id.servidor).setOnClickListener { trocarServidor() }
        findViewById<TextView>(R.id.menu).setOnClickListener { abrirMenu() }
        conexao.setOnClickListener { perguntarBaixarCopia() }          // tecla 📥: baixar os dados do PC
        status.setOnClickListener { if (pendente != null && modo == Modo.CADASTRO) procurarPorNome() }
        findViewById<Button>(R.id.enviar).setOnClickListener { confirmarEnvio() }
        findViewById<Button>(R.id.buscar).setOnClickListener { buscarDigitado() }
        digitar.setOnEditorActionListener { _, acao, _ ->
            if (acao == EditorInfo.IME_ACTION_SEARCH || acao == EditorInfo.IME_ACTION_DONE) { buscarDigitado(); true } else false
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (pendente != null) cancelarPendente()
                else if (modo != Modo.CONSULTA) entrarModo(Modo.CONSULTA) else finish()
            }
        })

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            ligarCamera()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), PEDIDO_CAMERA)
        }
        entrarModo(Modo.CONSULTA)
    }

    /** 01/12 (pedido do dono, economizar bateria): a tela fica acesa enquanto está sendo usada; 3 min sem bipar nem
     *  tocar, o app deixa o celular apagar a tela pelo tempo normal dele — e com a tela apagada a câmera desliga. */
    private val liberarTela = Runnable { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

    private fun emUso() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        principal.removeCallbacks(liberarTela)
        principal.postDelayed(liberarTela, TELA_ACESA_MS)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) emUso()
        return super.dispatchTouchEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        emUso()
        naTela = true
        testarServidor()
        copiaDoDia()                                  // passou do meio-dia e a cópia é de antes: baixa (1x no dia)
        agendarMeioDia()
        if (instalarAoVoltar && podeInstalar()) { instalarAoVoltar = false; baixarAtualizacao() }
        else if (SystemClock.elapsedRealtime() - versaoConferidaEm > 30 * 60 * 1000L) verificarVersao()
    }

    override fun onPause() {
        super.onPause()
        naTela = false
        principal.removeCallbacks(reconectar)
        principal.removeCallbacks(liberarTela)
        principal.removeCallbacks(copiaDoMeioDia)
        if (lanternaLigada) { lanternaLigada = false; cam?.cameraControl?.enableTorch(false) }
    }

    /** saiu do app (tela apagou, foi para outro app): volta para a consulta sem senha; as listas ficam guardadas */
    override fun onStop() {
        super.onStop()
        if (modo != Modo.CONSULTA) entrarModo(Modo.CONSULTA)
    }

    /** 02/12 (pedido do dono: o celular pesava no PC). A cópia dos dados (~5 MB; o PC leva 6–13 s para montá-la)
     *  é baixada pela tecla 📥 (embaixo, à esquerda da câmera) ou pelo ☰, e sozinha só às 12:01 (copiaDoDia). A consulta normal
     *  continua indo ao PC a cada bipe (preço do SysPDV na hora); a cópia só serve quando o PC não responde. */
    private fun perguntarBaixarCopia() {
        val d = AlertDialog.Builder(this)
            .setTitle("Baixar os dados do PC?")
            .setMessage("Cópia no celular: ${if (catalogo.vazio) "nenhuma" else quando()}.\n\n" +
                "Use depois de rodar o atualizar-banco no PC. O PC fica uns segundos ocupado.")
            .setPositiveButton("BAIXAR") { _, _ -> baixarCopia() }
            .setNegativeButton("Agora não", null)
            .create()
        segurar(d)
        d.show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PEDIDO_CAMERA) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) ligarCamera()
            else aviso("Sem a câmera, só dá para digitar o código.", "#AA5500")
        }
    }

    // ---------- menu das funções + senha ----------

    private fun abrirMenu() {
        val modos = Modo.values()
        val nomes = modos.map { m ->
            val qtd = m.lista?.let { listas.itens(it).length() } ?: 0
            (if (m == modo) "▶ " else "") + (if (m.senha) "🔒 " else "") + m.titulo +
                (if (qtd > 0) "  ($qtd na lista)" else "")
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Escolha a função")
            .setItems(nomes + "📥 Baixar os dados do PC agora\n(depois do atualizar-banco)" +
                    "🔄 Atualizar o app  (agora nº ${BuildConfig.VERSION_CODE})") { _, i ->
                if (i == modos.size) { perguntarBaixarCopia(); return@setItems }
                if (i == modos.size + 1) { verificarVersao(manual = true); return@setItems }
                val m = modos[i]
                if (m == modo) return@setItems
                if (m.senha) pedirSenha { entrarModo(m) } else entrarModo(m)
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun pedirSenha(ok: () -> Unit) {
        val campo = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "Senha"
            textSize = 24f
        }
        val d = AlertDialog.Builder(this)
            .setTitle("Senha")
            .setView(campo)
            .setPositiveButton("Entrar", null)
            .setNegativeButton("Cancelar", null)
            .create()
        d.setOnShowListener {
            val entrar = {
                if (campo.text.toString() == SENHA) { d.dismiss(); ok() }
                else { campo.setText(""); campo.error = "Senha errada"; som(false) }
            }
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { entrar() }
            campo.setOnEditorActionListener { _, _, _ -> entrar(); true }
            campo.requestFocus()
        }
        segurar(d)
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        d.show()
    }

    private fun entrarModo(m: Modo) {
        modo = m
        pendente = null
        pendenteAtual = null
        if (m == Modo.CONSULTA) faixaModo.visibility = View.GONE
        else {
            faixaModo.visibility = View.VISIBLE
            faixaModo.text = m.titulo.uppercase()
            faixaModo.setBackgroundColor(Color.parseColor(m.cor))
        }
        val emLista = m.lista != null
        painelLista.visibility = if (emLista) View.VISIBLE else View.GONE
        resultado.visibility = if (emLista) View.GONE else View.INVISIBLE      // aparece ao ler um produto
        findViewById<View>(R.id.custosCaixa).visibility = if (m == Modo.CUSTOS) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.atualNome).text = ""
        findViewById<TextView>(R.id.atualInfo).text = ""
        aviso(m.dica, "#222222")
        if (emLista) mostrarLista()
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
        if (media == null || consultando.get() || pausado) { img.close(); return }
        val giro = img.imageInfo.rotationDegrees
        val larg = if (giro % 180 == 0) img.width else img.height
        val alt = if (giro % 180 == 0) img.height else img.width
        leitor.process(InputImage.fromMediaImage(media, giro))
            .addOnSuccessListener { codigos ->
                // vários códigos na imagem (prateleira): vale o mais perto do meio (da linha vermelha)
                val c = codigos
                    .filter { b ->
                        val d = b.rawValue?.filter(Char::isDigit) ?: ""
                        d.length >= 6 && (b.format != Barcode.FORMAT_ITF || d.length == 14) && verificadorOk(b.format, d)
                    }
                    .minByOrNull { b ->
                        val r = b.boundingBox
                        if (r == null) Float.MAX_VALUE
                        else { val dx = r.exactCenterX() - larg / 2f; val dy = r.exactCenterY() - alt / 2f; dx * dx + dy * dy }
                    }
                    ?.rawValue?.filter(Char::isDigit)
                if (c != null) runOnUiThread { candidato(c) }
            }
            .addOnCompleteListener { img.close() }
    }

    /** 30/11: uma foto só já deu número errado (creme 7898488010160 lido 5861088010160, com verificador válido
     *  por coincidência). Código que o celular CONHECE (está na cópia do catálogo) vale na hora, como antes;
     *  código desconhecido (não existe, produto novo, cadastro) só vale quando duas fotos seguidas leem o MESMO. */
    private fun candidato(c: String) {
        val agora = SystemClock.elapsedRealtime()
        if (catalogo.achar(c) != null) {
            candidatoCodigo = ""
            lido(c)
        } else if (c == candidatoCodigo && agora - candidatoQuando < CONFIRMA_MS) {
            candidatoCodigo = ""
            lido(c)
        } else {
            candidatoCodigo = c
            candidatoQuando = agora
        }
    }

    /** dígito verificador dos códigos de barras de produto (EAN-13, EAN-8, UPC-A, ITF-14) */
    private fun verificadorOk(formato: Int, d: String): Boolean {
        val tamanho = when (formato) {
            Barcode.FORMAT_EAN_13 -> 13
            Barcode.FORMAT_EAN_8 -> 8
            Barcode.FORMAT_UPC_A -> 12
            Barcode.FORMAT_ITF -> 14
            else -> return true                       // UPC-E e Code 128 (códigos da loja): sem conta
        }
        if (d.length != tamanho) return formato == Barcode.FORMAT_UPC_A && d.length == 13 && verificador(d)
        return verificador(d)
    }

    private fun verificador(d: String): Boolean {
        var soma = 0
        for (i in 0 until d.length - 1) {
            val n = d[d.length - 2 - i] - '0'
            soma += if (i % 2 == 0) n * 3 else n
        }
        return (10 - soma % 10) % 10 == d.last() - '0'
    }

    private fun lido(codigo: String) {
        if (pausado) return
        val agora = SystemClock.elapsedRealtime()
        if (codigo == ultimoCodigo && agora - ultimoQuando < MESMO_CODIGO_MS) return
        ultimoCodigo = codigo
        ultimoQuando = agora
        consultar(codigo)
    }

    /** depois de fechar uma janelinha: volta a ler, sem reler na hora o código que ainda está na frente da câmera */
    private fun voltarALer() {
        pausado = false
        ultimoQuando = SystemClock.elapsedRealtime()
    }

    /** enquanto a janelinha estiver aberta a câmera não lê; conta várias abertas uma em cima da outra */
    private fun segurar(d: AlertDialog) {
        abertas++
        pausado = true
        d.setOnDismissListener {
            abertas = maxOf(0, abertas - 1)
            if (abertas == 0) voltarALer()
        }
    }

    private fun buscarDigitado() {
        val d = digitar.text.toString().filter(Char::isDigit)
        digitar.setText("")
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(digitar.windowToken, 0)
        if (d.isNotEmpty()) { ultimoCodigo = d; ultimoQuando = SystemClock.elapsedRealtime(); consultar(d) }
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

    /** resposta de uma consulta: produto (ao vivo ou da cópia), não existe, ou sem como saber */
    private sealed class Resposta {
        class Achou(val p: JSONObject, val copia: String?) : Resposta()
        object NaoExiste : Resposta()
        class SemConexao(val motivo: String) : Resposta()
    }

    private fun consultar(codigo: String) {
        if (!consultando.compareAndSet(false, true)) return
        emUso()                                       // bipou: a tela fica acesa mais 3 min
        aviso("Consultando $codigo…", "#222222")
        rede.execute {
            val r = try { pedir("/api/orc/consulta?codigo=" + URLEncoder.encode(codigo, "UTF-8")) } catch (e: Exception) { null }
            runOnUiThread {
                consultando.set(false)
                val resp: Resposta = when {
                    r == null -> daCopia(codigo, "SEM CONEXÃO COM O PC")
                    r.first == 200 -> try { mostrarConexao(true); Resposta.Achou(JSONObject(r.second), null) }
                                      catch (e: Exception) { Resposta.SemConexao("Resposta estranha do servidor") }
                    r.first == 404 -> { mostrarConexao(true); Resposta.NaoExiste }
                    else -> {
                        val msg = try { JSONObject(r.second).optString("erro") } catch (e: Exception) { "" }
                        daCopia(codigo, "Servidor: ${msg.ifEmpty { "erro ${r.first}" }}")
                    }
                }
                tratar(codigo, resp)
            }
        }
    }

    private fun daCopia(codigo: String, motivo: String): Resposta {
        mostrarConexao(false)
        val i = catalogo.achar(codigo) ?: return Resposta.SemConexao(motivo)
        return Resposta.Achou(catalogo.comoConsulta(i, codigo), "⚠ CÓPIA de ${quando()} — $motivo")
    }

    private fun tratar(codigo: String, r: Resposta) {
        when (modo) {
            Modo.PLAQUINHA -> when (r) {
                is Resposta.Achou -> {
                    mostrar(r.p, r.copia)
                    if (r.copia != null) {          // o PC não respondeu: quem imprime é o PC, então não dá agora
                        som(false)
                        aviso("SEM CONEXÃO COM O PC\nNão dá para imprimir agora", "#C05000")
                    } else { som(true); perguntarPlaquinha(r.p) }
                }
                is Resposta.NaoExiste -> naoEncontrado(codigo)
                is Resposta.SemConexao -> semConexao(codigo, r.motivo)
            }
            Modo.CONSULTA, Modo.CUSTOS -> when (r) {
                is Resposta.Achou -> { mostrar(r.p, r.copia); som(true); if (r.copia != null) aviso("⚠ ${r.copia}", "#C05000") }
                is Resposta.NaoExiste -> naoEncontrado(codigo)
                is Resposta.SemConexao -> semConexao(codigo, r.motivo)
            }
            Modo.SAIDA, Modo.PRECO -> when (r) {
                is Resposta.Achou -> {
                    som(true)
                    mostrarAtual(r.p, r.copia)
                    if (modo == Modo.SAIDA) adicionarSaida(r.p) else adicionarPreco(r.p)
                }
                is Resposta.NaoExiste -> naoEncontrado(codigo)
                is Resposta.SemConexao -> semConexao(codigo, r.motivo)
            }
            Modo.CADASTRO -> {
                val pend = pendente
                if (pend != null) { tratarBase(codigo, r, pend); return }
                when (r) {
                    is Resposta.Achou -> {
                        som(false)
                        mostrarAtual(r.p, r.copia)
                        aviso("JÁ CADASTRADO NO SISTEMA\n${r.p.optString("descricao")}", "#C00000")
                        jaCadastrado(codigo, r.p)
                    }
                    is Resposta.NaoExiste -> { som(true); aviso("Código $codigo não existe no sistema", "#006A20"); conferirNumero(codigo) }
                    is Resposta.SemConexao -> {
                        som(false)
                        aviso("${r.motivo}\nSem o PC não dá para conferir se o código já existe", "#C05000")
                    }
                }
            }
        }
    }

    // ---------- plaquinha (10/12, pedido do dono): o PC imprime na ELGIN, igual à página /plaquinhas ----------

    /** pergunta antes de imprimir: 1 plaquinha, várias, ou cancelar */
    private fun perguntarPlaquinha(p: JSONObject) {
        val procod = p.optString("procod").trim()
        if (procod.isEmpty()) { aviso("Este produto veio sem o código interno; não dá para imprimir", "#C00000"); return }
        val nome = p.optString("descricao")
        val preco = d(p, "preco")?.let { brl.format(it) } ?: "sem preço"
        val janela = AlertDialog.Builder(this)
            .setTitle("🏷 Imprimir plaquinha?")
            .setMessage("$nome\n$preco")
            .setPositiveButton("IMPRIMIR 1") { _, _ -> imprimirPlaquinha(procod, nome, 1) }
            .setNeutralButton("Várias…") { _, _ ->
                pedirNumero("Quantas plaquinhas?", "$nome\n(até $MAX_PLAQUINHAS)", "2") { q ->
                    imprimirPlaquinha(procod, nome, q.toInt().coerceIn(1, MAX_PLAQUINHAS))
                }
            }
            .setNegativeButton("Cancelar", null)
            .create()
        segurar(janela)
        janela.show()
    }

    private fun imprimirPlaquinha(procod: String, nome: String, copias: Int) {
        aviso("Mandando $copias plaquinha${if (copias > 1) "s" else ""} para o PC…\n$nome", "#222222")
        val corpo = JSONObject()
            .put("itens", JSONArray().put(JSONObject().put("procod", procod).put("copias", copias)))
            .toString().toByteArray(Charsets.UTF_8)
        rede.execute {
            val r = try {
                val con = URL("$base/api/plaq/imprimir").openConnection() as HttpURLConnection
                con.requestMethod = "POST"
                con.doOutput = true
                con.setFixedLengthStreamingMode(corpo.size)     // não reenvia sozinho (não imprime 2 vezes)
                con.connectTimeout = 3000
                con.readTimeout = 90000                          // a impressão pode demorar
                con.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                try {
                    con.outputStream.use { it.write(corpo) }
                    val st = con.responseCode
                    st to ((if (st < 400) con.inputStream else con.errorStream)
                        ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "")
                } finally { con.disconnect() }
            } catch (e: Exception) { null }
            runOnUiThread {
                when {
                    r == null -> { som(false); mostrarConexao(false)
                        aviso("SEM CONEXÃO COM O PC\nA plaquinha NÃO foi impressa", "#C05000") }
                    r.first == 200 -> {
                        som(true)
                        val o = try { JSONObject(r.second) } catch (e: Exception) { JSONObject() }
                        val n = o.optInt("impressas", copias)
                        val it0 = o.optJSONArray("itens")?.optJSONObject(0)
                        val preco = it0?.let { d(it, "preco") }?.let { brl.format(it) } ?: ""
                        aviso("✔ $n plaquinha${if (n > 1) "s" else ""} na impressora\n$nome  $preco", "#006A20")
                    }
                    else -> {
                        som(false)
                        val msg = try { JSONObject(r.second).optString("erro") } catch (e: Exception) { "" }
                        aviso("NÃO IMPRIMIU\n${msg.ifEmpty { "erro ${r.first} no PC" }}", "#C00000")
                    }
                }
            }
        }
    }

    private fun naoEncontrado(codigo: String) {
        som(false)
        if (modo.lista == null) resultado.visibility = View.INVISIBLE
        aviso("PRODUTO NÃO ENCONTRADO\ncódigo $codigo", "#C00000")
    }

    private fun semConexao(codigo: String, motivo: String) {
        som(false)
        if (modo.lista == null) resultado.visibility = View.INVISIBLE
        aviso("$motivo\nConfira se o celular está no Wi-Fi da loja" +
                if (catalogo.vazio) "" else "\n(código $codigo não está na cópia)", "#C05000")
    }

    private fun quando(): String {
        val g = catalogo.geradoEm
        return if (g.length >= 16) "${g.substring(8, 10)}/${g.substring(5, 7)} ${g.substring(11, 16)}"
        else hora.format(Date(catalogo.baixadoEm))
    }

    private fun d(p: JSONObject, k: String): Double? = if (!p.has(k) || p.isNull(k)) null else p.optDouble(k).takeIf { !it.isNaN() }
    private fun unidade(p: JSONObject) = if (p.optBoolean("pesavel")) "kg" else p.optString("unidade", "UN").ifEmpty { "UN" }.lowercase()

    /** consulta: NOME e PREÇO DE VENDA grandes, ESTOQUE menor; os CUSTOS só na "Consulta com custos" */
    private fun mostrar(p: JSONObject, copia: String?) {
        val preco = d(p, "preco")
        val reposicao = d(p, "custo_reposicao")
        val medio = d(p, "custo_medio")
        val estoque = d(p, "estoque") ?: 0.0
        val fator = d(p, "fator") ?: 1.0
        val un = unidade(p)
        val codigo = p.optString("codigo")

        findViewById<TextView>(R.id.nome).text = p.optString("descricao")
        findViewById<TextView>(R.id.cod).text = "cód $codigo · interno ${p.optString("procod")}"

        val est = findViewById<TextView>(R.id.estoque)
        est.text = "${num.format(estoque)} $un"
        est.setTextColor(if (estoque <= 0) Color.parseColor("#FF4040") else Color.WHITE)

        // o mesmo preço da tela do orçamento (o servidor já escolhe: lista dos 100 ou sistema); sem explicação
        findViewById<TextView>(R.id.precoTitulo).text = "PREÇO DE VENDA"
        findViewById<TextView>(R.id.preco).text = preco?.let { brl.format(it) } ?: "—"
        findViewById<TextView>(R.id.precoObs).text = if (un == "kg") "o kg" else ""

        findViewById<TextView>(R.id.reposicao).text = "Reposição\n" + (reposicao?.let { brl.format(it) } ?: "—")
        findViewById<TextView>(R.id.medio).text = "Médio\n" + (medio?.let { brl.format(it) } ?: "—")

        val obs = mutableListOf<String>()
        if (copia != null) obs += copia
        if (fator > 1) obs += "Código de caixa com ${num.format(fator)} (estoque e preço são por unidade)"
        else if (copia != null && codigo.length == 14) obs += "Pode ser código de caixa (a quantidade só aparece com conexão)"
        findViewById<TextView>(R.id.obs).text = obs.joinToString("\n")

        resultado.visibility = View.VISIBLE
        if (copia == null) aviso("✔ $codigo", "#006A20")
    }

    /** nas listas: o produto que acabou de passar, em cima da lista */
    private fun mostrarAtual(p: JSONObject, copia: String?) {
        val preco = d(p, "preco")
        val estoque = d(p, "estoque")
        findViewById<TextView>(R.id.atualNome).text = p.optString("descricao")
        findViewById<TextView>(R.id.atualInfo).text = listOfNotNull(
            preco?.let { brl.format(it) },
            estoque?.let { "estoque ${num.format(it)} ${unidade(p)}" },
            copia?.let { "(cópia)" }
        ).joinToString(" · ")
    }

    // ---------- listas ----------

    /** "4,50" ou "4.50" = 4,5 · "1.234,50" = 1234,5 (cada teclado de celular usa um separador) */
    private fun numero(txt: String): Double? {
        val t = txt.trim()
        val limpo = if (t.contains(',')) t.replace(".", "").replace(",", ".") else t
        return limpo.toDoubleOrNull()?.takeIf { it > 0 && it < 1_000_000 }
    }

    /** janelinha para digitar um número (quantidade ou preço). calculadora = true (mudar preço): uma calculadora
     *  pequena embaixo do campo, e o teclado só abre ao tocar no campo do preço */
    private fun pedirNumero(titulo: String, mensagem: String, inicial: String, calculadora: Boolean = false,
                            ok: (Double) -> Unit) {
        val campo = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(inicial)
            selectAll()                         // a 1ª tecla troca o número
            textSize = 30f
            imeOptions = EditorInfo.IME_ACTION_DONE
            if (calculadora) hint = "toque aqui para digitar"
        }
        // 30/11 (pedido do dono): com o teclado aberto o Cancelar ficava coberto. CANCELAR (vermelho) e OK (verde)
        // ficam EM CIMA, antes da mensagem e do campo.
        val cancelar = botaoCor("CANCELAR", "#B00020")
        val confirmarB = botaoCor("OK", "#0A7A2A")
        val conteudo = android.widget.ScrollView(this).apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(16), px(4), px(16), px(8))
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    for (b in listOf(cancelar, confirmarB)) {
                        val lp = LinearLayout.LayoutParams(0, px(52), 1f)
                        lp.setMargins(px(4), px(4), px(4), px(8))
                        addView(b, lp)
                    }
                })
                addView(TextView(this@MainActivity).apply {
                    text = mensagem
                    textSize = 17f
                    setTextColor(Color.parseColor("#DDDDDD"))
                })
                addView(campo)
                if (calculadora) addView(montarCalculadora(campo))
            })
        }
        val d = AlertDialog.Builder(this)
            .setTitle(titulo)
            .setView(conteudo)
            .create()
        val confirmar = {
            val v = numero(campo.text.toString())
            if (v == null) { campo.error = "Número inválido"; som(false) } else { d.dismiss(); ok(v) }
        }
        confirmarB.setOnClickListener { confirmar() }
        cancelar.setOnClickListener { d.dismiss() }
        campo.setOnEditorActionListener { _, _, _ -> confirmar(); true }
        d.setOnShowListener { if (!calculadora) campo.requestFocus() }
        segurar(d)
        d.window?.setSoftInputMode(if (calculadora) WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                                   else WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        d.show()
    }

    private fun px(dp: Int) = (dp * resources.displayMetrics.density).toInt()

    /** botão cheio de uma cor (OK verde, CANCELAR vermelho), com a borda amarela de "dá para tocar" */
    private fun botaoCor(texto: String, cor: String): TextView = TextView(this).apply {
        text = texto
        textSize = 18f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        fun fundo(c: Int) = android.graphics.drawable.GradientDrawable().apply {
            setColor(c)
            setStroke(px(2), Color.parseColor("#FFD400"))
            cornerRadius = px(10).toFloat()
        }
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), fundo(Color.parseColor("#FFD400")))
            addState(intArrayOf(), fundo(Color.parseColor(cor)))
        }
    }

    /** calculadora pequena (30/11, pedido do dono: fazer a conta sem outra calculadora).
     *  "USAR NO PREÇO" põe o resultado (2 casas) no campo do preço; o preço só vale ao apertar OK. */
    private fun montarCalculadora(destino: EditText): View {
        var expr = ""
        val visor = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.parseColor("#BBBBBB"))
            gravity = Gravity.END
            setBackgroundResource(R.drawable.caixa)
            setPadding(px(10), px(6), px(10), px(6))
            text = "calculadora"
        }
        fun mostrar() {
            visor.setTextColor(Color.WHITE)
            val r = calcular(expr)
            visor.text = when {
                expr.isEmpty() -> "0"
                r != null && expr.any { it in OPERACOES } -> "$expr\n= ${textoConta(r)}"
                else -> expr
            }
        }
        fun tecla(t: String) {
            when (t) {
                "C" -> expr = ""
                "⌫" -> expr = expr.dropLast(1)
                "=" -> calcular(expr)?.let { expr = textoConta(it) }
                "," -> {
                    val ultimo = expr.takeLastWhile { it !in OPERACOES }
                    if (!ultimo.contains(',')) expr += if (ultimo.isEmpty()) "0," else ","
                }
                "+", "−", "×", "÷" -> when {
                    expr.isEmpty() -> {}
                    expr.last() in OPERACOES -> expr = expr.dropLast(1) + t
                    else -> expr += t
                }
                "USAR" -> {
                    val r = calcular(expr)
                    if (r == null || r <= 0) { som(false); return }
                    destino.setText(String.format(Locale.US, "%.2f", r).replace('.', ','))
                    destino.setSelection(destino.text.length)
                    destino.error = null
                    return
                }
                else -> if (expr.length < 40) expr += t
            }
            mostrar()
        }
        val grade = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val linhas = listOf(
            listOf("7", "8", "9", "÷"), listOf("4", "5", "6", "×"), listOf("1", "2", "3", "−"),
            listOf(",", "0", "⌫", "+"), listOf("C", "=", "USAR")
        )
        for (linha in linhas) {
            val l = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (t in linha) {
                val b = TextView(this).apply {
                    text = if (t == "USAR") "USAR NO PREÇO ↑" else t
                    textSize = if (t == "USAR") 15f else 20f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(Color.parseColor(when {
                        t == "USAR" -> "#3CFF6E"
                        t in OPERACOES || t == "=" -> "#FFD400"
                        t == "C" || t == "⌫" -> "#FF7070"
                        else -> "#FFFFFF"
                    }))
                    gravity = Gravity.CENTER
                    setBackgroundResource(R.drawable.botao)
                    setOnClickListener { tecla(t) }
                }
                val lp = LinearLayout.LayoutParams(0, px(44), if (t == "USAR") 2f else 1f)
                lp.setMargins(px(3), px(3), px(3), px(3))
                l.addView(b, lp)
            }
            grade.addView(l)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, px(8), 0, 0)
            addView(visor)
            addView(grade)
        }
    }

    /** conta da calculadora: × e ÷ antes de + e − ; vírgula decimal. null = conta incompleta ou divisão por 0 */
    private fun calcular(e: String): Double? {
        val s = e.trimEnd(*OPERACOES.toCharArray())
        if (s.isEmpty()) return null
        val nums = mutableListOf<Double>()
        val ops = mutableListOf<Char>()
        var atual = StringBuilder()
        for (c in s) {
            if (c in OPERACOES) {
                nums += atual.toString().replace(',', '.').toDoubleOrNull() ?: return null
                ops += c
                atual = StringBuilder()
            } else atual.append(c)
        }
        nums += atual.toString().replace(',', '.').toDoubleOrNull() ?: return null
        val n2 = mutableListOf(nums[0])
        val o2 = mutableListOf<Char>()
        for (i in ops.indices) {
            when (ops[i]) {
                '×' -> n2[n2.lastIndex] = n2.last() * nums[i + 1]
                '÷' -> { if (nums[i + 1] == 0.0) return null; n2[n2.lastIndex] = n2.last() / nums[i + 1] }
                else -> { o2 += ops[i]; n2 += nums[i + 1] }
            }
        }
        var r = n2[0]
        for (i in o2.indices) r = if (o2[i] == '+') r + n2[i + 1] else r - n2[i + 1]
        return r
    }

    /** resultado com até 4 casas, vírgula, sem ponto de milhar (dá para continuar a conta em cima dele) */
    private fun textoConta(v: Double): String =
        String.format(Locale.US, "%.4f", v).trimEnd('0').trimEnd('.').replace('.', ',')

    private fun adicionarSaida(p: JSONObject) {
        val codigo = p.optString("codigo")
        val nome = p.optString("descricao")
        val fator = d(p, "fator") ?: 1.0
        val etiqueta = d(p, "valor_etiqueta")
        val un = unidade(p)
        fun item(qtd: Double) = JSONObject()
            .put("codigo", codigo).put("procod", p.optString("procod")).put("descricao", nome)
            .put("qtd", qtd).put("fator", fator).put("unidade", un)
            .put("valor_etiqueta", etiqueta ?: JSONObject.NULL).put("lido_em", listas.agora())
        if (etiqueta != null) {                      // etiqueta da balança: o valor já está no código, não pergunta
            listas.por(Listas.Tipo.SAIDA, item(1.0))
            aviso("✔ Etiqueta da balança ${brl.format(etiqueta)} na lista", "#006A20")
            mostrarLista(); return
        }
        val i = listas.indice(Listas.Tipo.SAIDA, codigo)
        val ja = if (i >= 0) listas.itens(Listas.Tipo.SAIDA).getJSONObject(i).optDouble("qtd", 0.0) else 0.0
        val pergunta = if (fator > 1) "Quantas CAIXAS? (cada uma com ${num.format(fator)})" else "Quantidade ($un)"
        pedirNumero(nome, pergunta + if (ja > 0) "\nJá tem ${num.format(ja)} na lista: o número digitado SOMA." else "", "1") { q ->
            listas.por(Listas.Tipo.SAIDA, item(ja + q))
            aviso("✔ ${num.format(ja + q)} × $nome", "#006A20")
            mostrarLista()
        }
    }

    private fun adicionarPreco(p: JSONObject) {
        val codigo = p.optString("codigo")
        val nome = p.optString("descricao")
        val atual = d(p, "preco")
        val i = listas.indice(Listas.Tipo.PRECO, codigo)
        val ja = if (i >= 0) listas.itens(Listas.Tipo.PRECO).getJSONObject(i).optDouble("preco_novo") else Double.NaN
        val msg = "Preço de venda agora: ${atual?.let { brl.format(it) } ?: "—"}" +
            (if (!ja.isNaN()) "\nNa lista já está ${brl.format(ja)}: o novo TROCA." else "") + "\nDigite o preço NOVO:"
        pedirNumero(nome, msg, "", calculadora = true) { novo ->
            listas.por(Listas.Tipo.PRECO, JSONObject()
                .put("codigo", codigo).put("procod", p.optString("procod")).put("descricao", nome)
                .put("preco_atual", atual ?: JSONObject.NULL).put("preco_novo", novo).put("lido_em", listas.agora()))
            aviso("✔ $nome → ${brl.format(novo)}", "#006A20")
            mostrarLista()
        }
    }

    /** cadastro: nome e preço do produto novo (antigo = mudar um que já está na lista) */
    private fun pedirCadastro(codigo: String, antigo: JSONObject?) {
        val caixa = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 10, 40, 0) }
        val nome = EditText(this).apply {
            hint = "Nome do produto"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            textSize = 20f
            setText(antigo?.optString("descricao") ?: "")
        }
        val preco = EditText(this).apply {
            hint = "Preço de venda"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            textSize = 24f
            setText(antigo?.optDouble("preco")?.takeIf { !it.isNaN() }?.let { num.format(it) } ?: "")
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        caixa.addView(nome); caixa.addView(preco)
        val d = AlertDialog.Builder(this)
            .setTitle("Produto novo · código $codigo")
            .setView(caixa)
            .setPositiveButton("Guardar", null)
            .setNegativeButton("Cancelar", null)
            .create()
        d.setOnShowListener {
            val confirmar = {
                val n = nome.text.toString().trim().uppercase()
                val v = numero(preco.text.toString())
                when {
                    n.length < 3 -> { nome.error = "Digite o nome"; nome.requestFocus(); som(false) }
                    v == null -> { preco.error = "Digite o preço"; preco.requestFocus(); som(false) }
                    else -> {
                        d.dismiss()
                        listas.por(Listas.Tipo.CADASTRO, JSONObject()
                            .put("acao", "novo").put("codigo", codigo).put("descricao", n).put("preco", v)
                            .put("lido_em", listas.agora()))
                        findViewById<TextView>(R.id.atualNome).text = n
                        findViewById<TextView>(R.id.atualInfo).text = "${brl.format(v)} · NOVO"
                        aviso("✔ Cadastro guardado: $n", "#006A20")
                        mostrarLista()
                    }
                }
            }
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { confirmar() }
            preco.setOnEditorActionListener { _, _, _ -> confirmar(); true }
            nome.requestFocus()
        }
        segurar(d)
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        d.show()
    }

    /** o código já existe: pode ser uma caixa cadastrada como unidade (ou com o multiplicador errado) */
    private fun jaCadastrado(codigo: String, p: JSONObject) {
        val fator = d(p, "fator") ?: 1.0
        val hoje = if (fator > 1) "Hoje este código vale ${num.format(fator)} unidades." else "Hoje este código vale 1 unidade."
        val d = AlertDialog.Builder(this)
            .setTitle("Código já cadastrado")
            .setMessage("${p.optString("descricao")}\ncód $codigo · interno ${p.optString("procod")}\n\n$hoje\n\n" +
                "Se este código é de um FARDO/CAIXA, dá para cadastrar o multiplicador.")
            .setPositiveButton("É FARDO/CAIXA") { _, _ -> aguardarBase(codigo, "mudar_para_caixa", p) }
            .setNegativeButton("OK, só conferir", null)
            .create()
        segurar(d)
        d.show()
    }

    /** antes de cadastrar um código que não existe: mostra o número GRANDE para conferir com o impresso
     *  (30/11: o creme entrou com 5861088010160 no lugar de 7898488010160) */
    private fun conferirNumero(codigo: String) {
        val mostrado = if (codigo.length == 13) "${codigo[0]} ${codigo.substring(1, 7)} ${codigo.substring(7)}" else codigo
        val estranho = codigo.length == 13 && !codigo.startsWith("789") && !codigo.startsWith("790") && !codigo.startsWith("2")
        val caixa = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 10, 40, 0) }
        caixa.addView(TextView(this).apply {
            text = mostrado
            textSize = 30f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.BLACK)
            gravity = Gravity.CENTER
            setPadding(0, 10, 0, 20)
        })
        if (estranho) caixa.addView(TextView(this).apply {
            text = "⚠ ATENÇÃO: não começa com 789 ou 790 (código do Brasil). Pode ser leitura errada."
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#C00000"))
            setPadding(0, 0, 0, 16)
        })
        caixa.addView(TextView(this).apply {
            text = "Compare com o número impresso embaixo das barras.\nÉ o mesmo?"
            textSize = 17f
        })
        val d = AlertDialog.Builder(this)
            .setTitle("Confira o número")
            .setView(caixa)
            .setPositiveButton("ESTÁ CERTO") { _, _ -> escolherTipoCadastro(codigo) }
            .setNegativeButton("LER DE NOVO") { _, _ -> ultimoCodigo = ""; aviso("Passe o código de novo", "#006A20") }
            .create()
        segurar(d)
        d.show()
    }

    /** código que não existe: produto novo, outro código de um produto que existe, ou fardo/caixa dele */
    private fun escolherTipoCadastro(codigo: String) {
        val opcoes = arrayOf(
            "PRODUTO NOVO\n(digitar nome e preço)",
            "ASSOCIAR a um produto que já existe\n(o mesmo produto, outro código de barras)",
            "FARDO / CAIXA de um produto que já existe\n(com a quantidade de unidades)"
        )
        val d = AlertDialog.Builder(this)
            .setTitle("Código $codigo não existe. O que é?")
            .setItems(opcoes) { _, i ->
                when (i) {
                    0 -> pedirCadastro(codigo, null)
                    1 -> aguardarBase(codigo, "associar")
                    2 -> aguardarBase(codigo, "caixa")
                }
            }
            .setNegativeButton("Cancelar", null)
            .create()
        segurar(d)
        d.show()
    }

    /** espera passar (ou procurar pelo nome) o produto que JÁ EXISTE */
    private fun aguardarBase(codigoNovo: String, acao: String, atual: JSONObject? = pendenteAtual) {
        pendente = codigoNovo to acao
        pendenteAtual = if (acao == "mudar_para_caixa") atual else null
        findViewById<TextView>(R.id.atualNome).text = when (acao) {
            "caixa" -> "FARDO/CAIXA"
            "mudar_para_caixa" -> "MUDAR PARA CAIXA"
            else -> "ASSOCIAR"
        } + " · código $codigoNovo"
        findViewById<TextView>(R.id.atualInfo).text = "Voltar (◁) cancela"
        aviso("Agora PASSE o produto que já existe (a UNIDADE)\nou TOQUE AQUI para procurar pelo nome", "#0B4FA8")
    }

    private fun cancelarPendente() {
        pendente = null
        pendenteAtual = null
        findViewById<TextView>(R.id.atualNome).text = ""
        findViewById<TextView>(R.id.atualInfo).text = ""
        aviso(modo.dica, "#222222")
    }

    private fun tratarBase(codigo: String, r: Resposta, pend: Pair<String, String>) {
        when (r) {
            is Resposta.Achou -> {
                val p = r.p
                when {
                    codigo == pend.first -> { som(false); aviso("Esse é o código da caixa. Passe a UNIDADE (ou toque aqui e procure pelo nome).", "#C00000") }
                    (d(p, "fator") ?: 1.0) > 1 ->
                        { som(false); aviso("Esse código já é de CAIXA. Passe a UNIDADE do produto.", "#C00000") }
                    else -> { som(true); confirmarBase(pend, p) }
                }
            }
            is Resposta.NaoExiste -> {
                if (codigo == pend.first) return            // a câmera releu o código novo: ignora
                som(false); aviso("Esse código também não existe.\nPasse um produto que JÁ está cadastrado.", "#C00000")
            }
            is Resposta.SemConexao -> { som(false); aviso("${r.motivo}\nSem o PC não dá para conferir o produto", "#C05000") }
        }
    }

    /** p = produto que já existe (no formato da consulta) */
    private fun confirmarBase(pend: Pair<String, String>, p: JSONObject) {
        val (codigoNovo, acao) = pend
        val nomeBase = p.optString("descricao")
        val atual = pendenteAtual
        fun guardar(fator: Double) {
            val item = JSONObject()
                .put("acao", acao).put("codigo", codigoNovo)
                .put("codigo_base", p.optString("codigo")).put("procod_base", p.optString("procod"))
                .put("descricao_base", nomeBase).put("fator", fator)
            if (acao == "mudar_para_caixa" && atual != null) item
                .put("procod_atual", atual.optString("procod")).put("descricao_atual", atual.optString("descricao"))
                .put("fator_atual", d(atual, "fator") ?: 1.0)
            listas.por(Listas.Tipo.CADASTRO, item.put("lido_em", listas.agora()))
            pendente = null
            pendenteAtual = null
            findViewById<TextView>(R.id.atualNome).text = nomeBase
            findViewById<TextView>(R.id.atualInfo).text =
                if (acao == "associar") "código $codigoNovo associado" else "código $codigoNovo = caixa com ${num.format(fator)}"
            aviso("✔ Guardado na lista", "#006A20")
            mostrarLista()
        }
        if (acao == "caixa" || acao == "mudar_para_caixa") {
            pedirNumero(nomeBase, "Código $codigoNovo.\nQuantas UNIDADES vêm no fardo/caixa?", "") { f ->
                if (f < 2 || f != Math.floor(f)) { som(false); aviso("O multiplicador tem que ser um número inteiro maior que 1", "#C00000") }
                else guardar(f)
            }
        } else {
            val d = AlertDialog.Builder(this)
                .setTitle("Associar?")
                .setMessage("O código $codigoNovo passa a ser do produto:\n\n$nomeBase\n(cód ${p.optString("codigo")} · interno ${p.optString("procod")})")
                .setPositiveButton("Associar") { _, _ -> guardar(1.0) }
                .setNegativeButton("Cancelar", null)
                .create()
            segurar(d)
            d.show()
        }
    }

    /** procurar o produto que já existe pelo nome (no PC; sem PC, na cópia do celular) */
    private fun procurarPorNome() {
        val pend = pendente ?: return
        val campo = EditText(this).apply {
            hint = "Parte do nome (ex.: arroz 5kg)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            textSize = 20f
            imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        val d = AlertDialog.Builder(this)
            .setTitle("Procurar pelo nome")
            .setView(campo)
            .setPositiveButton("Procurar", null)
            .setNegativeButton("Cancelar", null)
            .create()
        d.setOnShowListener {
            val ir = {
                val t = campo.text.toString().trim()
                if (t.length < 2) campo.error = "Digite pelo menos 2 letras"
                else { d.dismiss(); buscarNome(t, pend) }
            }
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { ir() }
            campo.setOnEditorActionListener { _, _, _ -> ir(); true }
            campo.requestFocus()
        }
        segurar(d)
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        d.show()
    }

    private fun buscarNome(texto: String, pend: Pair<String, String>) {
        aviso("Procurando \"$texto\"…", "#222222")
        rede.execute {
            val achados: List<JSONObject> = try {
                val r = pedir("/api/buscar?q=" + URLEncoder.encode(texto, "UTF-8"))
                if (r.first != 200) throw IllegalStateException()
                val arr = JSONObject(r.second).getJSONArray("resultados")
                (0 until arr.length()).map { arr.getJSONObject(it) }.map { o ->
                    JSONObject().put("descricao", o.optString("nome"))
                        .put("codigo", o.optString("ean").ifEmpty { o.optString("id_interno").trimStart('0') })
                        .put("procod", o.optString("id_interno").trimStart('0'))
                        .put("preco", o.opt("preco_venda") ?: JSONObject.NULL).put("fator", 1)
                }
            } catch (e: Exception) {
                catalogo.buscar(texto).map { catalogo.comoConsulta(it, it.ean) }
            }
            runOnUiThread {
                if (pendente != pend) return@runOnUiThread
                if (achados.isEmpty()) { som(false); aviso("Nada achado para \"$texto\"\nToque aqui para procurar de novo", "#C00000"); return@runOnUiThread }
                aguardarBase(pend.first, pend.second)
                val nomes = achados.map { o ->
                    o.optString("descricao") + "\n" + (d(o, "preco")?.let { brl.format(it) } ?: "") + "  cód " + o.optString("codigo")
                }.toTypedArray()
                val dlg = AlertDialog.Builder(this)
                    .setTitle("Qual é o produto? (${achados.size})")
                    .setItems(nomes) { _, i -> confirmarBase(pend, achados[i]) }
                    .setNegativeButton("Cancelar", null)
                    .create()
                segurar(dlg)
                dlg.show()
            }
        }
    }

    private fun mostrarLista() {
        val t = modo.lista ?: return
        val a = listas.itens(t)
        findViewById<TextView>(R.id.listaTitulo).text =
            if (a.length() == 0) "Lista vazia" else "${a.length()} item(ns) guardado(s) · toque num item para mudar ou tirar"
        findViewById<Button>(R.id.enviar).apply {
            isEnabled = a.length() > 0
            alpha = if (a.length() > 0) 1f else 0.4f
            text = if (a.length() > 0) "ENVIAR LISTA PARA O PC (${a.length()})" else "ENVIAR LISTA PARA O PC"
        }
        listaItens.removeAllViews()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val nome = o.optString("descricao").ifEmpty { o.optString("descricao_base") }
            val texto = when (t) {
                Listas.Tipo.SAIDA -> {
                    val et = if (o.isNull("valor_etiqueta")) null else o.optDouble("valor_etiqueta")
                    val f = o.optDouble("fator", 1.0)
                    (if (et != null) "Etiqueta ${brl.format(et)}" else "${num.format(o.optDouble("qtd"))} ${if (f > 1) "cx" else o.optString("unidade")}") +
                        " × $nome\ncód ${o.optString("codigo")}" + (if (f > 1) " · caixa com ${num.format(f)}" else "")
                }
                Listas.Tipo.PRECO -> {
                    val at = if (o.isNull("preco_atual")) null else o.optDouble("preco_atual")
                    "$nome\n${at?.let { brl.format(it) } ?: "—"}  →  ${brl.format(o.optDouble("preco_novo"))}"
                }
                Listas.Tipo.CADASTRO -> when (o.optString("acao", "novo")) {
                    "associar" -> "ASSOCIAR · cód ${o.optString("codigo")}\n→ ${o.optString("descricao_base")}"
                    "caixa" -> "CAIXA COM ${num.format(o.optDouble("fator"))} · cód ${o.optString("codigo")}\n→ ${o.optString("descricao_base")}"
                    "mudar_para_caixa" -> "VIRA CAIXA COM ${num.format(o.optDouble("fator"))} · cód ${o.optString("codigo")}\n" +
                        "era: ${o.optString("descricao_atual")}\n→ ${o.optString("descricao_base")}"
                    else -> "NOVO · $nome\ncód ${o.optString("codigo")} · ${brl.format(o.optDouble("preco"))}"
                }
            }
            val v = TextView(this).apply {
                text = texto
                setTextColor(Color.WHITE)
                textSize = 17f
                setPadding(24, 14, 24, 14)
                setBackgroundResource(R.drawable.botao)              // tocável: borda amarela
                setOnClickListener { opcoesItem(t, i, o) }
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = 10
            listaItens.addView(v, lp)
        }
    }

    private fun opcoesItem(t: Listas.Tipo, pos: Int, o: JSONObject) {
        val nome = o.optString("descricao").ifEmpty { o.optString("descricao_base") }
        val acao = o.optString("acao", "novo")
        val podeMudar = !(t == Listas.Tipo.SAIDA && !o.isNull("valor_etiqueta")) && !(t == Listas.Tipo.CADASTRO && acao == "associar")
        val opcoes = if (podeMudar) arrayOf("Mudar", "Tirar da lista") else arrayOf("Tirar da lista")
        AlertDialog.Builder(this)
            .setTitle(nome)
            .setItems(opcoes) { _, i ->
                when (opcoes[i]) {
                    "Tirar da lista" -> confirmarTirar(t, pos, nome)
                    "Mudar" -> when (t) {
                        Listas.Tipo.SAIDA -> pedirNumero(nome, "Quantidade certa:", num.format(o.optDouble("qtd"))) { q ->
                            listas.tirar(t, pos); listas.por(t, o.put("qtd", q)); mostrarLista()
                        }
                        Listas.Tipo.PRECO -> pedirNumero(nome, "Preço novo certo:", num.format(o.optDouble("preco_novo"))) { v ->
                            listas.tirar(t, pos); listas.por(t, o.put("preco_novo", v)); mostrarLista()
                        }
                        Listas.Tipo.CADASTRO -> if (acao == "caixa" || acao == "mudar_para_caixa")
                            pedirNumero(nome, "Quantas UNIDADES vêm no fardo/caixa?", num.format(o.optDouble("fator"))) { f ->
                                if (f < 2 || f != Math.floor(f)) aviso("O multiplicador tem que ser inteiro maior que 1", "#C00000")
                                else { listas.tirar(t, pos); listas.por(t, o.put("fator", f)); mostrarLista() }
                            }
                        else pedirCadastro(o.optString("codigo"), o)
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun confirmarTirar(t: Listas.Tipo, pos: Int, nome: String) {
        AlertDialog.Builder(this)
            .setMessage("Tirar \"$nome\" da lista?")
            .setPositiveButton("Tirar") { _, _ -> listas.tirar(t, pos); aviso("✖ Tirado: $nome", "#7A0000"); mostrarLista() }
            .setNegativeButton("Não", null)
            .show()
    }

    private fun confirmarEnvio() {
        val t = modo.lista ?: return
        val n = listas.itens(t).length()
        if (n == 0) return
        AlertDialog.Builder(this)
            .setTitle(t.titulo)
            .setMessage("Enviar $n item(ns) para o PC?")
            .setPositiveButton("Enviar") { _, _ -> enviar(t) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun enviar(t: Listas.Tipo) {
        val botao = findViewById<Button>(R.id.enviar)
        botao.isEnabled = false
        aviso("Enviando…", "#222222")
        rede.execute {
            val erro = listas.enviar(t, servidor)
            runOnUiThread {
                if (erro == null) {
                    som(true)
                    aviso("✔ LISTA ENVIADA PARA O PC", "#006A20")
                    findViewById<TextView>(R.id.atualNome).text = ""
                    findViewById<TextView>(R.id.atualInfo).text = ""
                } else {
                    som(false)
                    aviso("NÃO ENVIOU: $erro\nA lista continua guardada no celular.", "#C05000")
                }
                if (modo.lista == t) mostrarLista() else botao.isEnabled = true
            }
        }
    }

    // ---------- conexão, cópia do catálogo, versão nova ----------

    /** só confere se o PC responde (bolinha verde/laranja); não baixa nada */
    private fun testarServidor() {
        fundo.execute {
            val ok = try { pedir("/api/saude").first == 200 } catch (e: Exception) { false }
            runOnUiThread { mostrarConexao(ok) }
        }
    }

    /** só quando o dono aperta a tecla 📥 (ou o ☰) */
    /** automatico = a cópia do meio-dia: sem mexer na faixa de avisos (o dono pode estar bipando) */
    private fun baixarCopia(automatico: Boolean = false) {
        if (!baixandoCopia.compareAndSet(false, true)) return
        if (!automatico) aviso("Baixando os dados do PC…", "#444444")
        fundo.execute {
            val ok = catalogo.baixar(base)
            runOnUiThread {
                baixandoCopia.set(false)
                if (ok) mostrarConexao(true)
                if (automatico) { if (!ok) copiaAutoFalhouEm = System.currentTimeMillis() }
                else aviso(if (ok) "✔ Dados do celular atualizados (${catalogo.itens.size} produtos)"
                           else "Não deu para baixar os dados do PC", if (ok) "#006A20" else "#C05000")
            }
        }
    }

    /** 02/12 (pedido do dono): além da tecla 📥, a cópia é baixada sozinha 1 VEZ POR DIA, às 12:01 — o PC
     *  atualiza o catálogo dele às 12:00:00 (tarefa "BotCompras - atualizar catalogo", ~11 s), então 12:01 pega o
     *  catálogo novo sem disputar o PC. O app só roda aberto na tela: se às 12:01 estava fechado ou com a tela
     *  apagada, baixa na 1ª vez que for aberto depois disso (só uma vez no dia). Falhou: tenta de novo ao abrir,
     *  no máximo a cada 30 min. Nada mais é automático. */
    private var copiaAutoFalhouEm = 0L

    private fun meioDiaDeHoje(): Long = java.util.Calendar.getInstance().apply {
        set(java.util.Calendar.HOUR_OF_DAY, 12); set(java.util.Calendar.MINUTE, 1)
        set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun copiaDoDia() {
        val agora = System.currentTimeMillis()
        val m = meioDiaDeHoje()
        if (agora >= m && catalogo.baixadoEm < m && agora - copiaAutoFalhouEm > 30 * 60 * 1000L) baixarCopia(automatico = true)
    }

    private val copiaDoMeioDia = Runnable { copiaDoDia(); agendarMeioDia() }

    private fun agendarMeioDia() {
        principal.removeCallbacks(copiaDoMeioDia)
        val agora = System.currentTimeMillis()
        var alvo = meioDiaDeHoje()
        if (alvo <= agora) alvo += 24 * 60 * 60 * 1000L
        principal.postDelayed(copiaDoMeioDia, alvo - agora + 500)
    }

    /** 23/12 (pedido do dono): o "SEM PC" ficava parado na tela depois que o PC voltava. Enquanto estiver SEM PC e
     *  com o app na tela, repete o teste leve (/api/saude, não baixa nada) a cada 15 s. Conectou ou saiu do app: para.
     *  O próximo teste só é marcado depois da resposta do anterior, então nunca acumula pedidos no PC. */
    private val reconectar = Runnable { testarServidor() }
    private var naTela = false

    private var conectado: Boolean? = null
    private fun mostrarConexao(ok: Boolean?) {
        if (ok != null) conectado = ok
        principal.removeCallbacks(reconectar)
        if (conectado == false && naTela) principal.postDelayed(reconectar, RECONECTAR_MS)
        val copia = if (catalogo.vazio) "sem cópia" else "cópia ${quando()}"
        when (conectado) {
            true -> { conexao.text = "● PC conectado · $copia  📥"; conexao.setTextColor(Color.parseColor("#3CFF6E")) }
            false -> { conexao.text = "● SEM PC · $copia  📥"; conexao.setTextColor(Color.parseColor("#FF9A30")) }
            null -> { conexao.text = "● ligando… · $copia  📥"; conexao.setTextColor(Color.parseColor("#BBBBBB")) }
        }
    }

    /** procura uma montagem mais nova do app no GitHub (ao abrir e a cada 30 min); se houver, mostra a faixa
     *  amarela. manual = pedido pelo menu ☰: com versão nova já baixa e instala; sem, avisa que está em dia. */
    private fun verificarVersao(manual: Boolean = false) {
        val repo = BuildConfig.REPO
        if (repo.isEmpty()) return
        versaoConferidaEm = SystemClock.elapsedRealtime()
        if (manual) aviso("Procurando versão nova do app…", "#444444")
        Thread {
            try {
                val con = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection
                con.connectTimeout = 4000; con.readTimeout = 6000
                con.setRequestProperty("User-Agent", "Consulta300")
                con.setRequestProperty("Accept", "application/vnd.github+json")
                val corpo = con.inputStream.bufferedReader().use { it.readText() }
                con.disconnect()
                val n = Regex("montagem (\\d+)").find(JSONObject(corpo).optString("name"))?.groupValues?.get(1)?.toInt()
                runOnUiThread {
                    if (n != null && n > BuildConfig.VERSION_CODE) {
                        findViewById<TextView>(R.id.novaVersao).apply {
                            text = "⬇ Versão nova do app (nº $n). Toque aqui para atualizar."
                            visibility = View.VISIBLE
                            setOnClickListener { atualizar() }
                        }
                        if (manual) atualizar()
                    } else if (manual) aviso("✔ O app já está na versão mais nova (nº ${BuildConfig.VERSION_CODE})", "#006A20")
                }
            } catch (e: Exception) {                     // sem internet: tenta na próxima vez
                if (manual) runOnUiThread { aviso("Sem internet para procurar versão nova (${e.javaClass.simpleName})", "#C05000") }
            }
        }.start()
    }

    private var versaoConferidaEm = -10 * 60 * 60 * 1000L
    private var instalarAoVoltar = false
    private val baixandoApp = AtomicBoolean(false)

    private fun podeInstalar() = Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()

    /** atualizar pelo próprio app: na 1ª vez o Android pede para liberar "instalar apps" para o Consulta 300 */
    private fun atualizar() {
        if (podeInstalar()) { baixarAtualizacao(); return }
        val d = AlertDialog.Builder(this)
            .setTitle("Liberar a atualização (só na 1ª vez)")
            .setMessage("O Android vai abrir uma tela de permissão.\n\nLigue a chave \"Permitir desta fonte\" " +
                "e depois aperte VOLTAR. O app continua sozinho.")
            .setPositiveButton("ABRIR") { _, _ ->
                instalarAoVoltar = true
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")))
                } catch (e: Exception) {
                    instalarAoVoltar = false
                    aviso("Não abriu a tela de permissão: ${e.message}", "#C00000")
                }
            }
            .setNegativeButton("Agora não", null)
            .create()
        segurar(d)
        d.show()
    }

    /** baixa o app novo (mostra a % na faixa amarela) e abre o instalador do Android: falta só tocar em Instalar */
    private fun baixarAtualizacao() {
        if (!baixandoApp.compareAndSet(false, true)) return
        val faixa = findViewById<TextView>(R.id.novaVersao)
        faixa.visibility = View.VISIBLE
        faixa.text = "⬇ Baixando a versão nova… 0%"
        Thread {
            try {
                val pasta = java.io.File(cacheDir, "atualizacao").apply { mkdirs() }
                val tmp = java.io.File(pasta, "Consulta300.apk.tmp")
                val apk = java.io.File(pasta, "Consulta300.apk")
                val con = URL("https://github.com/${BuildConfig.REPO}/releases/latest/download/Consulta300.apk")
                    .openConnection() as HttpURLConnection
                con.connectTimeout = 10000; con.readTimeout = 20000
                con.setRequestProperty("User-Agent", "Consulta300")
                val total = con.contentLengthLong
                var lido = 0L
                var ultimaPct = -1
                con.inputStream.use { ent ->
                    tmp.outputStream().use { sai ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = ent.read(buf)
                            if (n < 0) break
                            sai.write(buf, 0, n)
                            lido += n
                            val pct = if (total > 0) (lido * 100 / total).toInt() else -1
                            if (pct != ultimaPct) {
                                ultimaPct = pct
                                runOnUiThread {
                                    faixa.text = if (pct >= 0) "⬇ Baixando a versão nova… $pct%"
                                                 else "⬇ Baixando a versão nova… ${lido / 1_000_000} MB"
                                }
                            }
                        }
                    }
                }
                con.disconnect()
                val cabeca = tmp.inputStream().use { val b = ByteArray(2); it.read(b); String(b) }
                if (tmp.length() < 1_000_000 || cabeca != "PK") throw IllegalStateException("arquivo baixado não é o app")
                apk.delete()
                if (!tmp.renameTo(apk)) throw IllegalStateException("não consegui guardar o arquivo")
                runOnUiThread {
                    faixa.text = "⬇ Versão nova baixada. Toque em INSTALAR na tela do Android."
                    faixa.setOnClickListener { abrirInstalador(apk) }
                    abrirInstalador(apk)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    faixa.text = "⚠ Não deu para baixar (${e.message ?: e.javaClass.simpleName}). Toque para tentar de novo."
                    faixa.setOnClickListener { atualizar() }
                }
            } finally {
                baixandoApp.set(false)
            }
        }.start()
    }

    private fun abrirInstalador(apk: java.io.File) {
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.arquivos", apk)
            startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            aviso("Não abriu o instalador: ${e.message}", "#C00000")
        }
    }

    // ---------- avisos ----------

    private fun aviso(texto: String, cor: String) {
        status.text = texto
        if (pendente != null && modo == Modo.CADASTRO) {
            // esperando o produto base: a faixa vira botão (tocar = procurar pelo nome), com borda amarela
            status.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor(cor))
                setStroke((3 * resources.displayMetrics.density).toInt(), Color.parseColor("#FFD400"))
                cornerRadius = 10 * resources.displayMetrics.density
            }
        } else status.setBackgroundColor(Color.parseColor(cor))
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
            .setMessage("Padrão: $SERVIDOR_PADRAO\n(as listas vão para a porta ${Listas.PORTA_RECEBEDOR} do mesmo PC)")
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
