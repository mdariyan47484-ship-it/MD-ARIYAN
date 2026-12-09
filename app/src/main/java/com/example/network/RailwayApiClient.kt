package com.example.network

import android.content.Context
import android.util.Base64
import com.example.python.RuntimeVault
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class RailwayAccountInfo(
  val ok: Boolean,
  val userId: String = "",
  val email: String = "",
  val name: String = "",
  val projectId: String = "",
  val projectName: String = "",
  val serviceId: String = "",
  val environmentId: String = "",
  val runnerUrl: String = "",
  val tokenType: String = "ACCOUNT",
  val newlyProvisioned: Boolean = false,
  val errorMessage: String = "",
)

data class RailwaySetupStatus(
  val ok: Boolean,
  val ready: Boolean = false,
  val phase: String = "CONNECTING",
  val progress: Float = 0f,
  val message: String = "",
  val installedPackages: List<String> = emptyList(),
  val errorMessage: String = "",
)

data class RailwayRemoteStartResult(
  val ok: Boolean,
  val sessionId: String = "",
  val errorMessage: String = "",
  val authError: Boolean = false,
  val expiredError: Boolean = false,
  val languageTamper: Boolean = false,
  val updateLink: String? = null,
)

data class RailwayLogsPage(
  val ok: Boolean,
  val running: Boolean = false,
  val exitCode: Int? = null,
  val nextOffset: Int = 0,
  val lines: List<String> = emptyList(),
  val waitingInput: Boolean = false,
  val waitingPrompt: String = "",
  val errorMessage: String = "",
)

data class RailwayUpgradeOutcome(
  val ready: Boolean,
  val upgraded: Boolean = false,
  val errorMessage: String = "",
)

object RailwayApiClient {

  private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

  private const val DEFAULT_CLOUD_PYTHON_IMAGE = "python:3.11-slim"
  private const val DEFAULT_PROJECT_NAME = "ariyan-glory-runner"
  private const val DEFAULT_SERVICE_NAME = "glory-cloud-runner"

  @Volatile
  private var cachedGraphQlUrl: String = ""

  @Volatile
  internal var robolectricGraphQlUrlOverride: String? = null

  @Volatile
  internal var robolectricHealthProbeOverride: ((String) -> Boolean)? = null

  fun getLoginUrl(context: Context): String = RuntimeVault.resolveRailwayLoginUrl(context)

  fun getTokensUrl(context: Context): String = RuntimeVault.resolveRailwayTokensUrl(context)

  private fun resolveGraphQlUrl(context: Context? = null): String {
    if (com.example.security.NativeShieldBridge.isRobolectricHost()) {
      robolectricGraphQlUrlOverride?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
    }
    cachedGraphQlUrl.takeIf { it.isNotBlank() }?.let { return it }
    val resolved = context?.let { RuntimeVault.resolveRailwayGraphQlUrl(it) }.orEmpty().trim()
    if (resolved.isNotBlank()) {
      cachedGraphQlUrl = resolved
    }
    return resolved
  }

  val DEFAULT_CLOUD_PACKAGES: List<String> = listOf(
    "requests",
    "urllib3",
    "certifi",
    "charset-normalizer",
    "idna",
    "pycryptodome",
    "PySocks",
    "websocket-client",
    "colorama",
    "rich",
    "beautifulsoup4",
    "httpx",
    "aiohttp",
    "telethon",
    "pyrogram",
    "tgcrypto",
    "cryptography",
    "pyjwt",
    "user-agent",
    "fake-useragent",
  )

  private fun buildClient(
    connectSec: Long = 12L,
    readSec: Long = 22L,
    writeSec: Long = 15L,
    callSec: Long = 30L,
  ): OkHttpClient {
    return OkHttpClient.Builder()
      .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
      .connectTimeout(connectSec, TimeUnit.SECONDS)
      .readTimeout(readSec, TimeUnit.SECONDS)
      .writeTimeout(writeSec, TimeUnit.SECONDS)
      .callTimeout(callSec, TimeUnit.SECONDS)
      .build()
  }

  private val apiClient: OkHttpClient by lazy { buildClient() }
  private val robolectricTestClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT))
      .connectTimeout(6, TimeUnit.SECONDS)
      .readTimeout(10, TimeUnit.SECONDS)
      .build()
  }
  private val pollClient: OkHttpClient by lazy { buildClient(connectSec = 6L, readSec = 10L, writeSec = 8L, callSec = 14L) }

  private fun isDisallowedHost(host: String): Boolean {
    val clean = host.removePrefix("[").removeSuffix("]").lowercase()
    if (clean == "localhost" || clean.endsWith(".local") || clean.endsWith(".internal") || clean.endsWith(".localhost")) {
      return true
    }
    if (clean == "::1" || clean.startsWith("fe80:") || clean.startsWith("fc") || clean.startsWith("fd")) {
      return true
    }
    val ipv4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""").matchEntire(clean)
    if (ipv4 != null) {
      val a = ipv4.groupValues[1].toIntOrNull() ?: return true
      val b = ipv4.groupValues[2].toIntOrNull() ?: return true
      if (a == 0 || a == 10 || a == 127) return true
      if (a == 169 && b == 254) return true
      if (a == 172 && b in 16..31) return true
      if (a == 192 && b == 168) return true
    }
    return false
  }

  fun normalizeRunnerBaseUrl(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return ""
    val withScheme = when {
      trimmed.startsWith("https://", ignoreCase = true) -> trimmed
      trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring(7)
      else -> "https://$trimmed"
    }
    return try {
      val uri = URI(withScheme)
      if (!uri.scheme.equals("https", ignoreCase = true)) return ""
      val host = uri.host?.trim()?.lowercase().orEmpty()
      if (host.isEmpty() || !host.contains('.') || isDisallowedHost(host)) return ""
      val path = uri.path?.trim()?.trimEnd('/').orEmpty()
      val portSuffix = if (uri.port != -1 && uri.port != 443) ":${uri.port}" else ""
      "https://$host$portSuffix$path"
    } catch (_: Throwable) {
      ""
    }
  }

  fun isTokenFormatPlausible(rawToken: String): Boolean {
    val token = rawToken.trim()
    if (token.length < 16 || token.length > 512) return false
    if (token.any { it.isWhitespace() || it.code < 33 || it.code > 126 }) return false
    return true
  }

  private fun postGraphQl(
    token: String,
    query: String,
    variables: JSONObject? = null,
    useProjectHeader: Boolean = false,
    context: Context? = null,
  ): JSONObject {
    val graphQlUrl = resolveGraphQlUrl(context)
    if (graphQlUrl.isBlank()) {
      throw IllegalStateException("Railway endpoint shield verification failed.")
    }
    val bodyObj = JSONObject().apply {
      put("query", query)
      if (variables != null) {
        put("variables", variables)
      }
    }
    val reqBuilder = Request.Builder()
      .url(graphQlUrl)
      .post(bodyObj.toString().toRequestBody(JSON_MEDIA_TYPE))
      .header("Content-Type", "application/json")
      .header("Accept", "application/json")
    if (useProjectHeader) {
      reqBuilder.header("Project-Access-Token", token)
    } else {
      reqBuilder.header("Authorization", "Bearer $token")
    }
    val client = if (com.example.security.NativeShieldBridge.isRobolectricHost() &&
      !robolectricGraphQlUrlOverride.isNullOrBlank()
    ) {
      robolectricTestClient
    } else {
      apiClient
    }
    client.newCall(reqBuilder.build()).execute().use { resp ->
      val bodyStr = resp.body?.string().orEmpty()
      if (!resp.isSuccessful && bodyStr.isBlank()) {
        throw IllegalStateException("Railway HTTP ${resp.code}")
      }
      return try {
        JSONObject(bodyStr)
      } catch (_: Throwable) {
        throw IllegalStateException("Invalid response from Railway (${resp.code})")
      }
    }
  }

  private fun parseGraphQlError(resp: JSONObject): String {
    val errors = resp.optJSONArray("errors") ?: return ""
    if (errors.length() == 0) return ""
    val first = errors.optJSONObject(0) ?: return "Railway API rejected the request."
    return first.optString("message", "Railway API error.")
  }

  private enum class ProbeHealthState {
    LIVE,
    WAKING,
    UNAVAILABLE,
  }

  private data class HealthProbeDetails(
    val state: ProbeHealthState,
    val rev: Int = 0,
    val ready: Boolean = false,
  )

  private fun probeHealthDetailsSync(baseUrl: String, railwayToken: String): HealthProbeDetails {
    val cleanBase = normalizeRunnerBaseUrl(baseUrl)
    if (cleanBase.isEmpty()) return HealthProbeDetails(ProbeHealthState.UNAVAILABLE)
    if (com.example.security.NativeShieldBridge.isRobolectricHost()) {
      robolectricHealthProbeOverride?.let { fn ->
        return if (fn(cleanBase)) {
          HealthProbeDetails(ProbeHealthState.LIVE, rev = RailwayServerGenerator.SERVER_REV, ready = true)
        } else {
          HealthProbeDetails(ProbeHealthState.UNAVAILABLE)
        }
      }
    }
    return try {
      val req = Request.Builder()
        .url("$cleanBase/health")
        .get()
        .header("Accept", "application/json")
        .header("Authorization", "Bearer $railwayToken")
        .build()
      pollClient.newCall(req).execute().use { resp ->
        if (resp.isSuccessful) {
          val body = resp.body?.string().orEmpty()
          val obj = runCatching { JSONObject(body) }.getOrNull()
          return if (obj?.optBoolean("ok", false) == true) {
            HealthProbeDetails(
              state = ProbeHealthState.LIVE,
              rev = obj.optInt("rev", 0),
              ready = obj.optBoolean("ready", false),
            )
          } else {
            HealthProbeDetails(ProbeHealthState.UNAVAILABLE)
          }
        }
        if (resp.code == 502 || resp.code == 503 || resp.code == 504) {
          HealthProbeDetails(ProbeHealthState.WAKING)
        } else {
          HealthProbeDetails(ProbeHealthState.UNAVAILABLE)
        }
      }
    } catch (_: java.net.SocketTimeoutException) {
      HealthProbeDetails(ProbeHealthState.WAKING)
    } catch (_: Throwable) {
      HealthProbeDetails(ProbeHealthState.UNAVAILABLE)
    }
  }

  private fun probeHealthStateSync(baseUrl: String, railwayToken: String): ProbeHealthState {
    return probeHealthDetailsSync(baseUrl, railwayToken).state
  }

  private fun probeHealthSync(baseUrl: String, railwayToken: String): Boolean {
    return probeHealthStateSync(baseUrl, railwayToken) == ProbeHealthState.LIVE
  }

  private fun discoverExistingRunnerDomainSync(
    token: String,
    projectsEdges: JSONArray?,
    useProjectHeader: Boolean,
  ): Triple<String, String, String>? {
    if (projectsEdges == null) return null
    val candidateDomains = mutableListOf<Triple<String, String, String>>()
    val prioritizedDomains = mutableListOf<Triple<String, String, String>>()
    for (pIdx in 0 until projectsEdges.length()) {
      val pNode = projectsEdges.optJSONObject(pIdx)?.optJSONObject("node") ?: continue
      val projectId = pNode.optString("id", "")
      val projName = pNode.optString("name", "").lowercase()
      val envEdges = pNode.optJSONObject("environments")?.optJSONArray("edges")
      val svcEdges = pNode.optJSONObject("services")?.optJSONArray("edges")
      if (envEdges == null || svcEdges == null) continue
      for (eIdx in 0 until envEdges.length()) {
        val envId = envEdges.optJSONObject(eIdx)?.optJSONObject("node")?.optString("id", "").orEmpty()
        if (envId.isBlank()) continue
        for (sIdx in 0 until svcEdges.length()) {
          val svcNode = svcEdges.optJSONObject(sIdx)?.optJSONObject("node") ?: continue
          val svcId = svcNode.optString("id", "")
          val svcName = svcNode.optString("name", "").lowercase()
          val isGloryCandidate = svcName == DEFAULT_SERVICE_NAME ||
            projName == DEFAULT_PROJECT_NAME ||
            svcName.contains("glory") ||
            svcName.contains("ariyan") ||
            svcName.contains("runner") ||
            projName.contains("glory") ||
            projName.contains("ariyan")
          val instEdges = svcNode.optJSONObject("serviceInstances")?.optJSONArray("edges") ?: continue
          for (iIdx in 0 until instEdges.length()) {
            val instNode = instEdges.optJSONObject(iIdx)?.optJSONObject("node") ?: continue
            val instEnvId = instNode.optString("environmentId", envId)
            if (instEnvId != envId) continue
            val svcDomains = instNode.optJSONObject("domains")?.optJSONArray("serviceDomains") ?: continue
            for (dIdx in 0 until svcDomains.length()) {
              val domain = svcDomains.optJSONObject(dIdx)?.optString("domain", "").orEmpty().trim()
              if (domain.isBlank()) continue
              val entry = Triple(projectId, svcId, normalizeRunnerBaseUrl(domain))
              if (entry.third.isNotEmpty()) {
                if (isGloryCandidate) {
                  prioritizedDomains.add(entry)
                } else {
                  candidateDomains.add(entry)
                }
              }
            }
          }
        }
      }
    }
    val wakingFallback = mutableListOf<Triple<String, String, String>>()
    for (entry in prioritizedDomains) {
      when (probeHealthStateSync(entry.third, token)) {
        ProbeHealthState.LIVE -> return entry
        ProbeHealthState.WAKING -> wakingFallback.add(entry)
        ProbeHealthState.UNAVAILABLE -> Unit
      }
    }
    if (wakingFallback.isNotEmpty()) {
      return wakingFallback.first()
    }
    for (entry in candidateDomains) {
      if (probeHealthStateSync(entry.third, token) == ProbeHealthState.LIVE) {
        return entry
      }
    }
    return null
  }

  private data class ExistingRunnerCandidate(
    val projectId: String,
    val envId: String,
    val serviceId: String,
    val existingDomain: String,
  )

  private data class ProvisionOutcome(
    val projectId: String = "",
    val serviceId: String = "",
    val runnerUrl: String = "",
    val errorMessage: String = "",
    val reusedExisting: Boolean = false,
  )

  private fun pickPrimaryEnvId(envEdges: JSONArray?): String {
    if (envEdges == null || envEdges.length() == 0) return ""
    var fallback = ""
    for (i in 0 until envEdges.length()) {
      val node = envEdges.optJSONObject(i)?.optJSONObject("node") ?: continue
      val id = node.optString("id", "").trim()
      val name = node.optString("name", "").trim().lowercase()
      if (id.isNotBlank()) {
        if (fallback.isBlank()) fallback = id
        if (name == "production") return id
      }
    }
    return fallback
  }

  private fun findExistingGloryService(projectsEdges: JSONArray?): ExistingRunnerCandidate? {
    if (projectsEdges == null) return null
    var firstServiceWithoutDomain: ExistingRunnerCandidate? = null
    for (pIdx in 0 until projectsEdges.length()) {
      val pNode = projectsEdges.optJSONObject(pIdx)?.optJSONObject("node") ?: continue
      val projectId = pNode.optString("id", "")
      val projName = pNode.optString("name", "").lowercase()
      val envId = pickPrimaryEnvId(pNode.optJSONObject("environments")?.optJSONArray("edges"))
      if (projectId.isBlank() || envId.isBlank()) continue
      val isGloryProject = projName == DEFAULT_PROJECT_NAME ||
        projName.contains("glory") ||
        projName.contains("ariyan")
      val svcEdges = pNode.optJSONObject("services")?.optJSONArray("edges") ?: continue
      for (sIdx in 0 until svcEdges.length()) {
        val svcNode = svcEdges.optJSONObject(sIdx)?.optJSONObject("node") ?: continue
        val svcId = svcNode.optString("id", "")
        val svcName = svcNode.optString("name", "").lowercase()
        val isMatch = svcName == DEFAULT_SERVICE_NAME ||
          isGloryProject ||
          svcName.contains("glory") ||
          svcName.contains("ariyan") ||
          svcName.contains("runner")
        if (!isMatch || svcId.isBlank()) continue
        var foundDomain = ""
        val instEdges = svcNode.optJSONObject("serviceInstances")?.optJSONArray("edges")
        if (instEdges != null) {
          for (iIdx in 0 until instEdges.length()) {
            val instNode = instEdges.optJSONObject(iIdx)?.optJSONObject("node") ?: continue
            val instEnvId = instNode.optString("environmentId", envId)
            if (instEnvId != envId) continue
            val svcDomains = instNode.optJSONObject("domains")?.optJSONArray("serviceDomains") ?: continue
            for (dIdx in 0 until svcDomains.length()) {
              val domain = svcDomains.optJSONObject(dIdx)?.optString("domain", "").orEmpty().trim()
              val norm = normalizeRunnerBaseUrl(domain)
              if (norm.isNotEmpty()) {
                foundDomain = norm
                break
              }
            }
            if (foundDomain.isNotEmpty()) break
          }
        }
        val candidate = ExistingRunnerCandidate(
          projectId = projectId,
          envId = envId,
          serviceId = svcId,
          existingDomain = foundDomain,
        )
        if (foundDomain.isNotEmpty()) {
          return candidate
        }
        if (firstServiceWithoutDomain == null) {
          firstServiceWithoutDomain = candidate
        }
      }
    }
    return firstServiceWithoutDomain
  }

  private fun createProjectWithFallback(
    token: String,
    workspaceId: String,
    context: Context?,
  ): Triple<String, String, String> {
    val query = """
      mutation CreateProject(${'$'}input: ProjectCreateInput!) {
        projectCreate(input: ${'$'}input) {
          id
          environments { edges { node { id name } } }
        }
      }
    """.trimIndent()

    val attempts = buildList {
      if (workspaceId.isNotBlank()) {
        add(JSONObject().apply {
          put("input", JSONObject().apply {
            put("name", DEFAULT_PROJECT_NAME)
            put("workspaceId", workspaceId)
          })
        })
      }
      add(JSONObject().apply {
        put("input", JSONObject().apply {
          put("name", DEFAULT_PROJECT_NAME)
        })
      })
    }

    var lastErr = ""
    for (vars in attempts) {
      val resp = postGraphQl(token = token, query = query, variables = vars, context = context)
      val proj = resp.optJSONObject("data")?.optJSONObject("projectCreate")
      if (proj != null && proj.optString("id", "").isNotBlank()) {
        val pid = proj.optString("id", "")
        val eid = pickPrimaryEnvId(proj.optJSONObject("environments")?.optJSONArray("edges"))
        if (pid.isNotBlank() && eid.isNotBlank()) {
          return Triple(pid, eid, "")
        }
      }
      val err = parseGraphQlError(resp)
      if (err.isNotBlank()) lastErr = err
    }
    return Triple("", "", lastErr)
  }

  private fun provisionRunnerServiceSync(
    token: String,
    workspaceId: String,
    projectsEdges: JSONArray?,
    runnerImage: String,
    runnerRepo: String,
    context: Context? = null,
  ): ProvisionOutcome {
    val existingRunner = findExistingGloryService(projectsEdges)
    var projectId = existingRunner?.projectId.orEmpty()
    var envId = existingRunner?.envId.orEmpty()
    var serviceId = existingRunner?.serviceId.orEmpty()
    var existingDomain = existingRunner?.existingDomain.orEmpty()
    var lastError = ""

    if (projectId.isNotBlank() && serviceId.isNotBlank() && existingDomain.isNotBlank()) {
      val probe = probeHealthDetailsSync(existingDomain, token)
      if (probe.state == ProbeHealthState.LIVE && probe.rev >= RailwayServerGenerator.SERVER_REV) {
        return ProvisionOutcome(
          projectId = projectId,
          serviceId = serviceId,
          runnerUrl = existingDomain,
          reusedExisting = true,
        )
      }
    }

    if (projectId.isBlank() || envId.isBlank()) {
      // Also look for an existing project already named ariyan-glory-runner (or glory/ariyan)
      if (projectsEdges != null) {
        for (pIdx in 0 until projectsEdges.length()) {
          val pNode = projectsEdges.optJSONObject(pIdx)?.optJSONObject("node") ?: continue
          val pName = pNode.optString("name", "")
          if (pName.equals(DEFAULT_PROJECT_NAME, ignoreCase = true) ||
            pName.contains("glory", ignoreCase = true) ||
            pName.contains("ariyan", ignoreCase = true)
          ) {
            val pid = pNode.optString("id", "")
            val eid = pickPrimaryEnvId(pNode.optJSONObject("environments")?.optJSONArray("edges"))
            if (pid.isNotBlank() && eid.isNotBlank()) {
              projectId = pid
              envId = eid
              break
            }
          }
        }
      }
    }

    if (projectId.isBlank() || envId.isBlank()) {
      val (createdPid, createdEid, createErr) = createProjectWithFallback(token, workspaceId, context)
      if (createdPid.isNotBlank() && createdEid.isNotBlank()) {
        projectId = createdPid
        envId = createdEid
      } else {
        if (createErr.isNotBlank()) lastError = createErr
        // Fallback: reuse first existing Railway project if account is at free project limit
        if (projectsEdges != null && projectsEdges.length() > 0) {
          val firstProj = projectsEdges.optJSONObject(0)?.optJSONObject("node")
          val pid = firstProj?.optString("id", "").orEmpty()
          val eid = pickPrimaryEnvId(firstProj?.optJSONObject("environments")?.optJSONArray("edges"))
          if (pid.isNotBlank() && eid.isNotBlank()) {
            projectId = pid
            envId = eid
          }
        }
      }
    }

    if (projectId.isBlank() || envId.isBlank()) {
      return ProvisionOutcome(
        errorMessage = lastError.ifBlank { "Could not create or access a Railway project for your cloud runner." },
      )
    }

    val useZeroConfigInlineBootstrap = runnerImage.isBlank() && runnerRepo.isBlank()
    if (serviceId.isBlank()) {
      val effectiveImage = when {
        runnerImage.isNotBlank() -> runnerImage.trim()
        runnerRepo.isNotBlank() -> ""
        else -> DEFAULT_CLOUD_PYTHON_IMAGE
      }
      val sourceJson = JSONObject().apply {
        if (effectiveImage.isNotBlank()) put("image", effectiveImage)
        else put("repo", runnerRepo.trim())
      }
      val createSvcVars = JSONObject().apply {
        put(
          "input",
          JSONObject().apply {
            put("projectId", projectId)
            put("name", DEFAULT_SERVICE_NAME)
            put("source", sourceJson)
          },
        )
      }
      val createSvcResp = postGraphQl(
        token = token,
        query = """
          mutation CreateService(${'$'}input: ServiceCreateInput!) {
            serviceCreate(input: ${'$'}input) { id name }
          }
        """.trimIndent(),
        variables = createSvcVars,
        context = context,
      )
      serviceId = createSvcResp.optJSONObject("data")?.optJSONObject("serviceCreate")?.optString("id", "").orEmpty()
      if (serviceId.isBlank()) {
        val svcErr = parseGraphQlError(createSvcResp)
        return ProvisionOutcome(
          errorMessage = svcErr.ifBlank { "Railway service creation failed." },
        )
      }
    }

    if (useZeroConfigInlineBootstrap) {
      val bootB64 = RailwayServerGenerator.generateCompressedBootstrapB64()
      val varVars = JSONObject().apply {
        put(
          "input",
          JSONObject().apply {
            put("projectId", projectId)
            put("environmentId", envId)
            put("serviceId", serviceId)
            put(
              "variables",
              JSONObject().apply {
                put("PORT", "8080")
                put("PYTHONUNBUFFERED", "1")
                put("PIP_NO_CACHE_DIR", "1")
                put("ARIYAN_BOOT_PY", bootB64)
              },
            )
          },
        )
      }
      val varResp = postGraphQl(
        token = token,
        query = """
          mutation UpsertVars(${'$'}input: VariableCollectionUpsertInput!) {
            variableCollectionUpsert(input: ${'$'}input)
          }
        """.trimIndent(),
        variables = varVars,
        context = context,
      )
      val varErr = parseGraphQlError(varResp)
      if (varErr.isNotBlank()) {
        return ProvisionOutcome(errorMessage = "Railway environment configuration failed: $varErr")
      }

      val startCmd = "/bin/sh -c 'pip install --no-cache-dir -q flask gunicorn pycryptodome && echo \"${'$'}ARIYAN_BOOT_PY\" | base64 -d | gzip -d > /tmp/s.py && exec gunicorn -b 0.0.0.0:${'$'}{PORT:-8080} --workers 1 --threads 16 --timeout 0 --chdir /tmp s:app'"
      val instVars = JSONObject().apply {
        put("serviceId", serviceId)
        put("environmentId", envId)
        put(
          "input",
          JSONObject().apply {
            put("startCommand", startCmd)
          },
        )
      }
      val instResp = postGraphQl(
        token = token,
        query = """
          mutation UpdateServiceInstance(${'$'}serviceId: String!, ${'$'}environmentId: String!, ${'$'}input: ServiceInstanceUpdateInput!) {
            serviceInstanceUpdate(serviceId: ${'$'}serviceId, environmentId: ${'$'}environmentId, input: ${'$'}input)
          }
        """.trimIndent(),
        variables = instVars,
        context = context,
      )
      val instErr = parseGraphQlError(instResp)
      if (instErr.isNotBlank()) {
        return ProvisionOutcome(errorMessage = "Railway start command setup failed: $instErr")
      }
    }

    var normalizedUrl = existingDomain
    if (normalizedUrl.isBlank()) {
      val domainQuery = """
        mutation CreateDomain(${'$'}input: ServiceDomainCreateInput!) {
          serviceDomainCreate(input: ${'$'}input) { id domain }
        }
      """.trimIndent()
      val domainAttempts = listOf(
        JSONObject().apply {
          put("input", JSONObject().apply {
            put("environmentId", envId)
            put("serviceId", serviceId)
            put("targetPort", 8080)
          })
        },
        JSONObject().apply {
          put("input", JSONObject().apply {
            put("environmentId", envId)
            put("serviceId", serviceId)
          })
        },
      )
      for (dVars in domainAttempts) {
        val domainResp = postGraphQl(token = token, query = domainQuery, variables = dVars, context = context)
        val domain = domainResp.optJSONObject("data")?.optJSONObject("serviceDomainCreate")?.optString("domain", "").orEmpty()
        normalizedUrl = normalizeRunnerBaseUrl(domain)
        if (normalizedUrl.isNotEmpty()) break
        val dErr = parseGraphQlError(domainResp)
        if (dErr.isNotBlank()) lastError = dErr
      }
    }

    if (normalizedUrl.isEmpty()) {
      return ProvisionOutcome(
        errorMessage = lastError.ifBlank { "Railway service domain creation failed." },
      )
    }

    // Trigger deployment to ensure latest variables & startCommand are running on container
    runCatching {
      val deployVars = JSONObject().apply {
        put("serviceId", serviceId)
        put("environmentId", envId)
      }
      postGraphQl(
        token = token,
        query = """
          mutation DeployService(${'$'}serviceId: String!, ${'$'}environmentId: String!) {
            serviceInstanceDeploy(serviceId: ${'$'}serviceId, environmentId: ${'$'}environmentId)
          }
        """.trimIndent(),
        variables = deployVars,
        context = context,
      )
    }

    return ProvisionOutcome(
      projectId = projectId,
      serviceId = serviceId,
      runnerUrl = normalizedUrl,
    )
  }

  private fun parseProjectsArrayQuery(
    token: String,
    workspaceId: String,
    context: Context?,
  ): JSONArray? {
    val q = if (workspaceId.isNotBlank()) {
      """
        query WorkspaceProjects(${'$'}workspaceId: String!) {
          projects(first: 15, workspaceId: ${'$'}workspaceId) {
            edges {
              node {
                id
                name
                environments { edges { node { id name } } }
                services {
                  edges {
                    node {
                      id
                      name
                      serviceInstances {
                        edges {
                          node {
                            environmentId
                            domains { serviceDomains { domain } }
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
          }
        }
      """.trimIndent()
    } else {
      """
        query TokenProjects {
          projects(first: 15) {
            edges {
              node {
                id
                name
                environments { edges { node { id name } } }
                services {
                  edges {
                    node {
                      id
                      name
                      serviceInstances {
                        edges {
                          node {
                            environmentId
                            domains { serviceDomains { domain } }
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
          }
        }
      """.trimIndent()
    }
    val vars = if (workspaceId.isNotBlank()) JSONObject().apply { put("workspaceId", workspaceId) } else null
    return runCatching {
      postGraphQl(token = token, query = q, variables = vars, context = context)
        .optJSONObject("data")
        ?.optJSONObject("projects")
        ?.optJSONArray("edges")
    }.getOrNull()
  }

  private fun mergeProjectEdges(vararg arrays: JSONArray?): JSONArray {
    val merged = JSONArray()
    val seenIds = HashSet<String>()
    for (arr in arrays) {
      if (arr == null) continue
      for (i in 0 until arr.length()) {
        val edge = arr.optJSONObject(i) ?: continue
        val pid = edge.optJSONObject("node")?.optString("id", "").orEmpty().trim()
        if (pid.isNotEmpty() && !seenIds.add(pid)) continue
        merged.put(edge)
      }
    }
    return merged
  }

  private fun collectAllProjectEdges(
    token: String,
    initialEdges: JSONArray?,
    workspaceIds: List<String>,
    context: Context?,
  ): JSONArray {
    val parts = mutableListOf<JSONArray?>()
    parts.add(initialEdges)
    for (wsId in workspaceIds.distinct()) {
      if (wsId.isNotBlank()) {
        parts.add(parseProjectsArrayQuery(token, wsId, context))
      }
    }
    if (workspaceIds.isEmpty() || findExistingGloryService(mergeProjectEdges(*parts.toTypedArray())) == null) {
      parts.add(parseProjectsArrayQuery(token, "", context))
    }
    return mergeProjectEdges(*parts.toTypedArray())
  }

  suspend fun verifyTokenAndResolveRunner(
    context: Context,
    rawToken: String,
    configuredRunnerUrl: String = "",
    configuredRunnerImage: String = "",
    configuredRunnerRepo: String = "",
    manualRunnerOverride: String = "",
  ): RailwayAccountInfo = withContext(Dispatchers.IO) {
    val token = rawToken.trim()
    if (!isTokenFormatPlausible(token)) {
      return@withContext RailwayAccountInfo(
        ok = false,
        errorMessage = "Please enter a valid Railway API token (min 16 characters, no spaces).",
      )
    }

    val queryWithWorkspaces = """
      query VerifyRailwayAccount {
        me {
          id
          email
          name
          workspaces {
            id
            name
          }
          projects(first: 15) {
            edges {
              node {
                id
                name
                environments {
                  edges {
                    node { id name }
                  }
                }
                services {
                  edges {
                    node {
                      id
                      name
                      serviceInstances {
                        edges {
                          node {
                            environmentId
                            domains {
                              serviceDomains { domain }
                            }
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
          }
        }
      }
    """.trimIndent()

    var accountEmail = ""
    var accountName = ""
    var userId = ""
    var firstWorkspaceId = ""
    var tokenType = "ACCOUNT"
    var projectsEdges: JSONArray? = null

    try {
      val meResp = postGraphQl(token, queryWithWorkspaces, useProjectHeader = false, context = context)
      val meNode = meResp.optJSONObject("data")?.optJSONObject("me")
      if (meNode != null && meNode.optString("id", "").isNotBlank()) {
        userId = meNode.optString("id", "")
        accountEmail = meNode.optString("email", "")
        accountName = meNode.optString("name", "")
        val directEdges = meNode.optJSONObject("projects")?.optJSONArray("edges")
        val wsArr = meNode.optJSONArray("workspaces")
        val wsIds = buildList {
          if (wsArr != null) {
            for (i in 0 until wsArr.length()) {
              wsArr.optJSONObject(i)?.optString("id", "")?.trim()?.takeIf { it.isNotBlank() }?.let(::add)
            }
          }
        }
        firstWorkspaceId = wsIds.firstOrNull().orEmpty()
        projectsEdges = collectAllProjectEdges(token, directEdges, wsIds, context)
      } else {
        // Fallback 1: Workspace-scoped / OAuth API token (`externalWorkspaces` / `apiTokenContext` / root `projects`)
        val wsIds = linkedSetOf<String>()
        var resolvedWsName = ""

        runCatching {
          val extResp = postGraphQl(
            token = token,
            query = "query VerifyExternalWs { externalWorkspaces { id name } }",
            useProjectHeader = false,
            context = context,
          )
          val extArr = extResp.optJSONObject("data")?.optJSONArray("externalWorkspaces")
          if (extArr != null) {
            for (i in 0 until extArr.length()) {
              val node = extArr.optJSONObject(i) ?: continue
              val id = node.optString("id", "").trim()
              val name = node.optString("name", "").trim()
              if (id.isNotBlank()) wsIds.add(id)
              if (resolvedWsName.isBlank() && name.isNotBlank()) resolvedWsName = name
            }
          }
        }

        if (wsIds.isEmpty()) {
          runCatching {
            val ctxResp = postGraphQl(
              token = token,
              query = "query VerifyWorkspaceCtx { apiTokenContext { workspaces { id name } } }",
              useProjectHeader = false,
              context = context,
            )
            val ctxWsArr = ctxResp.optJSONObject("data")?.optJSONObject("apiTokenContext")?.optJSONArray("workspaces")
            if (ctxWsArr != null) {
              for (i in 0 until ctxWsArr.length()) {
                val node = ctxWsArr.optJSONObject(i) ?: continue
                val id = node.optString("id", "").trim()
                val name = node.optString("name", "").trim()
                if (id.isNotBlank()) wsIds.add(id)
                if (resolvedWsName.isBlank() && name.isNotBlank()) resolvedWsName = name
              }
            }
          }
        }

        val rootProjectsResp = runCatching {
          postGraphQl(
            token = token,
            query = """
              query VerifyTokenProjects {
                projects(first: 15) {
                  edges {
                    node {
                      id
                      name
                      environments { edges { node { id name } } }
                      services {
                        edges {
                          node {
                            id
                            name
                            serviceInstances {
                              edges {
                                node {
                                  environmentId
                                  domains { serviceDomains { domain } }
                                }
                              }
                            }
                          }
                        }
                      }
                    }
                  }
                }
              }
            """.trimIndent(),
            useProjectHeader = false,
            context = context,
          )
        }.getOrNull()
        val rootProjectsObj = rootProjectsResp?.optJSONObject("data")?.optJSONObject("projects")
        val rootProjectsErr = if (rootProjectsResp != null) parseGraphQlError(rootProjectsResp) else ""
        val rootProjectsAuthorized = rootProjectsObj != null && rootProjectsErr.isBlank()

        if (wsIds.isNotEmpty() || rootProjectsAuthorized) {
          tokenType = "WORKSPACE"
          firstWorkspaceId = wsIds.firstOrNull().orEmpty()
          accountName = resolvedWsName.ifBlank { "Railway Workspace" }
          userId = firstWorkspaceId.ifBlank { "rw_workspace" }
          val rootEdges = rootProjectsObj?.optJSONArray("edges")
          projectsEdges = collectAllProjectEdges(token, rootEdges, wsIds.toList(), context)
        } else {
          // Fallback 2: Project token (`Project-Access-Token` header)
          val projResp = postGraphQl(
            token = token,
            query = """
              query VerifyProjectToken {
                projectToken {
                  projectId
                  environmentId
                }
              }
            """.trimIndent(),
            useProjectHeader = true,
            context = context,
          )
          val pt = projResp.optJSONObject("data")?.optJSONObject("projectToken")
          if (pt != null && pt.optString("projectId", "").isNotBlank()) {
            val ptProjId = pt.optString("projectId", "")
            tokenType = "PROJECT"
            userId = ptProjId
            accountName = "Railway Project"
            accountEmail = pt.optString("environmentId", "")
            val singleProjResp = runCatching {
              postGraphQl(
                token = token,
                query = """
                  query SingleProject(${'$'}id: String!) {
                    project(id: ${'$'}id) {
                      id
                      name
                      environments { edges { node { id name } } }
                      services {
                        edges {
                          node {
                            id
                            name
                            serviceInstances {
                              edges {
                                node {
                                  environmentId
                                  domains { serviceDomains { domain } }
                                }
                              }
                            }
                          }
                        }
                      }
                    }
                  }
                """.trimIndent(),
                variables = JSONObject().apply { put("id", ptProjId) },
                useProjectHeader = true,
                context = context,
              )
            }.getOrNull()
            val pNode = singleProjResp?.optJSONObject("data")?.optJSONObject("project")
            if (pNode != null) {
              projectsEdges = JSONArray().apply {
                put(JSONObject().apply { put("node", pNode) })
              }
            }
          } else {
            val rawErr = listOf(
              parseGraphQlError(meResp),
              rootProjectsErr,
              parseGraphQlError(projResp),
            ).firstOrNull { it.isNotBlank() }.orEmpty()
            val errMsg = when {
              rawErr.contains("Not Authorized", ignoreCase = true) ->
                "Railway rejected this token. Tap 'Create API' -> 'Account Created' -> create an Account or Workspace Token and copy the secret."
              rawErr.isNotBlank() -> rawErr
              else -> "Invalid or expired Railway API token."
            }
            return@withContext RailwayAccountInfo(ok = false, errorMessage = errMsg)
          }
        }
      }
    } catch (t: Throwable) {
      return@withContext RailwayAccountInfo(
        ok = false,
        errorMessage = "Railway API check failed: ${t.localizedMessage ?: "Network error"}",
      )
    }

    // 1. User-supplied manual runner override (optional)
    val manualNorm = normalizeRunnerBaseUrl(manualRunnerOverride)
    if (manualNorm.isNotEmpty()) {
      return@withContext RailwayAccountInfo(
        ok = true,
        userId = userId,
        email = accountEmail,
        name = accountName,
        runnerUrl = manualNorm,
        tokenType = tokenType,
        newlyProvisioned = false,
      )
    }

    // 2. Auto-discovered live or waking service inside user's Railway account
    val discovered = discoverExistingRunnerDomainSync(token, projectsEdges, useProjectHeader = false)
    if (discovered != null) {
      val probe = probeHealthDetailsSync(discovered.third, token)
      val needsUpgrade = (tokenType == "ACCOUNT" || tokenType == "WORKSPACE") &&
        probe.state == ProbeHealthState.LIVE &&
        probe.rev < RailwayServerGenerator.SERVER_REV
      if (!needsUpgrade) {
        return@withContext RailwayAccountInfo(
          ok = true,
          userId = userId,
          email = accountEmail,
          name = accountName,
          projectId = discovered.first,
          serviceId = discovered.second,
          runnerUrl = discovered.third,
          tokenType = tokenType,
          newlyProvisioned = false,
        )
      }
    }

    // 3. Auto-provision cloud runner service (or reuse existing project/service without creating duplicates!)
    var provisionErr = ""
    if (tokenType == "ACCOUNT" || tokenType == "WORKSPACE") {
      val outcome = runCatching {
        provisionRunnerServiceSync(
          token = token,
          workspaceId = firstWorkspaceId,
          projectsEdges = projectsEdges,
          runnerImage = configuredRunnerImage,
          runnerRepo = configuredRunnerRepo,
          context = context,
        )
      }.getOrElse { ex ->
        ProvisionOutcome(errorMessage = ex.localizedMessage ?: "Provisioning request failed")
      }
      if (outcome.runnerUrl.isNotEmpty()) {
        return@withContext RailwayAccountInfo(
          ok = true,
          userId = userId,
          email = accountEmail,
          name = accountName,
          projectId = outcome.projectId,
          serviceId = outcome.serviceId,
          runnerUrl = outcome.runnerUrl,
          tokenType = tokenType,
          newlyProvisioned = !outcome.reusedExisting,
        )
      }
      provisionErr = outcome.errorMessage
    }

    // 4. Shared Admin configured Railway Runner URL (fallback if provisioning unavailable)
    val adminNorm = normalizeRunnerBaseUrl(configuredRunnerUrl)
    if (adminNorm.isNotEmpty()) {
      return@withContext RailwayAccountInfo(
        ok = true,
        userId = userId,
        email = accountEmail,
        name = accountName,
        projectId = "",
        serviceId = "",
        runnerUrl = adminNorm,
        tokenType = tokenType,
        newlyProvisioned = false,
      )
    }

    val who = accountEmail.ifBlank { accountName }.ifBlank { userId }
    val detail = provisionErr.ifBlank {
      "Ensure your Railway account is verified on railway.com or paste a .up.railway.app URL."
    }
    return@withContext RailwayAccountInfo(
      ok = false,
      userId = userId,
      email = accountEmail,
      name = accountName,
      errorMessage = "Railway token verified ($who), auto-setup failed: $detail",
    )
  }

  suspend fun checkRunnerHealth(runnerUrl: String, railwayToken: String): Boolean =
    withContext(Dispatchers.IO) {
      probeHealthSync(runnerUrl, railwayToken)
    }

  suspend fun ensureRunnerUpToDateForSession(
    context: Context,
    runnerUrl: String,
    railwayToken: String,
  ): RailwayUpgradeOutcome = withContext(Dispatchers.IO) {
    val cleanBase = normalizeRunnerBaseUrl(runnerUrl)
    if (cleanBase.isEmpty()) {
      return@withContext RailwayUpgradeOutcome(ready = false, errorMessage = "Server URL is missing or invalid.")
    }
    var probe = probeHealthDetailsSync(cleanBase, railwayToken)
    if (probe.state == ProbeHealthState.WAKING) {
      val wakeDeadline = System.currentTimeMillis() + 20_000L
      while (probe.state == ProbeHealthState.WAKING && System.currentTimeMillis() < wakeDeadline) {
        try {
          Thread.sleep(2_000L)
        } catch (_: InterruptedException) {
          break
        }
        probe = probeHealthDetailsSync(cleanBase, railwayToken)
      }
    }
    if (probe.state == ProbeHealthState.LIVE && probe.rev >= RailwayServerGenerator.SERVER_REV) {
      return@withContext RailwayUpgradeOutcome(ready = true, upgraded = false)
    }
    if (probe.state == ProbeHealthState.UNAVAILABLE) {
      return@withContext RailwayUpgradeOutcome(
        ready = false,
        errorMessage = "Cloud server unreachable. Check your connection or verify Railway API.",
      )
    }
    if (probe.state == ProbeHealthState.WAKING) {
      return@withContext RailwayUpgradeOutcome(
        ready = false,
        errorMessage = "Cloud server is waking up. Wait a few seconds and tap START again.",
      )
    }

    // Outdated Railway server detected (rev < SERVER_REV): auto-upgrade via user's Railway API token
    val info = verifyTokenAndResolveRunner(context = context, rawToken = railwayToken)
    if (!info.ok) {
      return@withContext RailwayUpgradeOutcome(
        ready = false,
        errorMessage = "Cloud runner update required (rev ${probe.rev} < ${RailwayServerGenerator.SERVER_REV}): ${info.errorMessage}",
      )
    }
    val targetUrl = normalizeRunnerBaseUrl(info.runnerUrl).ifBlank { cleanBase }
    if (!info.newlyProvisioned) {
      val recheck = probeHealthDetailsSync(targetUrl, railwayToken)
      return@withContext if (recheck.state == ProbeHealthState.LIVE && recheck.rev >= RailwayServerGenerator.SERVER_REV) {
        RailwayUpgradeOutcome(ready = true, upgraded = false)
      } else {
        RailwayUpgradeOutcome(
          ready = false,
          errorMessage = "Cloud runner update required (rev ${recheck.rev} < ${RailwayServerGenerator.SERVER_REV}). Reconnect an Account/Workspace Railway API token.",
        )
      }
    }
    val deadline = System.currentTimeMillis() + 90_000L
    while (System.currentTimeMillis() < deadline) {
      val latest = probeHealthDetailsSync(targetUrl, railwayToken)
      if (latest.state == ProbeHealthState.LIVE && latest.rev >= RailwayServerGenerator.SERVER_REV) {
        return@withContext RailwayUpgradeOutcome(ready = true, upgraded = true)
      }
      try {
        Thread.sleep(2_500L)
      } catch (_: InterruptedException) {
        break
      }
    }
    val finalProbe = probeHealthDetailsSync(targetUrl, railwayToken)
    if (finalProbe.state == ProbeHealthState.LIVE && finalProbe.rev >= RailwayServerGenerator.SERVER_REV) {
      RailwayUpgradeOutcome(ready = true, upgraded = true)
    } else {
      RailwayUpgradeOutcome(
        ready = false,
        errorMessage = "Cloud runner is still updating (rev ${finalProbe.rev}). Wait 15s and tap START again.",
      )
    }
  }

  suspend fun triggerRemoteModuleSetup(
    runnerUrl: String,
    railwayToken: String,
    packages: List<String> = DEFAULT_CLOUD_PACKAGES,
  ): RailwaySetupStatus = withContext(Dispatchers.IO) {
    val cleanBase = normalizeRunnerBaseUrl(runnerUrl)
    if (cleanBase.isEmpty()) {
      return@withContext RailwaySetupStatus(ok = false, errorMessage = "Invalid Railway runner URL.")
    }
    return@withContext try {
      val payload = JSONObject().apply {
        put("packages", JSONArray(packages))
        put("app", "ARIYAN_GLORY_PRO")
      }.toString()
      val req = Request.Builder()
        .url("$cleanBase/setup")
        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .header("Authorization", "Bearer $railwayToken")
        .build()
      apiClient.newCall(req).execute().use { resp ->
        val raw = resp.body?.string().orEmpty()
        if (!resp.isSuccessful) {
          return@withContext RailwaySetupStatus(
            ok = false,
            errorMessage = "Cloud setup trigger failed (HTTP ${resp.code})",
          )
        }
        val obj = JSONObject(raw)
        val pkgsArr = obj.optJSONArray("installedPackages")
        val pkgList = buildList {
          if (pkgsArr != null) {
            for (i in 0 until pkgsArr.length()) {
              pkgsArr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
            }
          }
        }
        RailwaySetupStatus(
          ok = obj.optBoolean("ok", true),
          ready = obj.optBoolean("ready", false),
          phase = obj.optString("phase", "INSTALLING"),
          progress = obj.optDouble("progress", 0.2).toFloat().coerceIn(0f, 1f),
          message = obj.optString("message", "Installing Python cloud runtime modules…"),
          installedPackages = pkgList,
        )
      }
    } catch (t: Throwable) {
      RailwaySetupStatus(
        ok = false,
        errorMessage = "Cannot reach Railway runner: ${t.localizedMessage ?: "Network error"}",
      )
    }
  }

  suspend fun fetchRemoteSetupStatus(
    runnerUrl: String,
    railwayToken: String,
  ): RailwaySetupStatus = withContext(Dispatchers.IO) {
    val cleanBase = normalizeRunnerBaseUrl(runnerUrl)
    if (cleanBase.isEmpty()) {
      return@withContext RailwaySetupStatus(ok = false, errorMessage = "Invalid Railway runner URL.")
    }
    return@withContext try {
      val req = Request.Builder()
        .url("$cleanBase/setup/status")
        .get()
        .header("Accept", "application/json")
        .header("Authorization", "Bearer $railwayToken")
        .build()
      pollClient.newCall(req).execute().use { resp ->
        val raw = resp.body?.string().orEmpty()
        if (!resp.isSuccessful) {
          return@withContext RailwaySetupStatus(
            ok = false,
            errorMessage = "Setup status HTTP ${resp.code}",
          )
        }
        val obj = JSONObject(raw)
        val pkgsArr = obj.optJSONArray("installedPackages")
        val pkgList = buildList {
          if (pkgsArr != null) {
            for (i in 0 until pkgsArr.length()) {
              pkgsArr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
            }
          }
        }
        RailwaySetupStatus(
          ok = obj.optBoolean("ok", true),
          ready = obj.optBoolean("ready", false),
          phase = obj.optString("phase", "INSTALLING"),
          progress = obj.optDouble("progress", 0.0).toFloat().coerceIn(0f, 1f),
          message = obj.optString("message", "Configuring cloud Python environment…"),
          installedPackages = pkgList,
          errorMessage = obj.optString("error", ""),
        )
      }
    } catch (t: Throwable) {
      RailwaySetupStatus(
        ok = false,
        errorMessage = t.localizedMessage ?: "Polling timeout",
      )
    }
  }

  suspend fun startRemoteSession(
    runnerUrl: String,
    railwayToken: String,
    sessionId: String,
    payloadBytes: ByteArray,
    secret: String,
    appKeyBytes: ByteArray?,
    nowEpochMs: Long,
    payloadFileName: String = "bundle.a9x",
    accountLines: List<String> = emptyList(),
    shieldKeyB64: String = "",
  ): RailwayRemoteStartResult = withContext(Dispatchers.IO) {
    val cleanBase = normalizeRunnerBaseUrl(runnerUrl)
    if (cleanBase.isEmpty()) {
      return@withContext RailwayRemoteStartResult(
        ok = false,
        errorMessage = "Server URL is missing or invalid.",
      )
    }
    val payloadB64 = Base64.encodeToString(payloadBytes, Base64.NO_WRAP)
    val appKeyB64 = if (appKeyBytes != null && appKeyBytes.isNotEmpty()) {
      Base64.encodeToString(appKeyBytes, Base64.NO_WRAP)
    } else {
      ""
    }
    return@withContext try {
      val body = JSONObject().apply {
        put("sessionId", sessionId)
        put("payloadB64", payloadB64)
        put("payloadFileName", payloadFileName)
        put("secret", secret)
        if (shieldKeyB64.isNotBlank()) {
          put("shieldKeyB64", shieldKeyB64)
        }
        put("appKeyB64", appKeyB64)
        put("nowEpochMs", nowEpochMs)
        if (accountLines.isNotEmpty()) {
          put("accountLines", JSONArray(accountLines))
        }
      }.toString()
      val req = Request.Builder()
        .url("$cleanBase/session/start")
        .post(body.toRequestBody(JSON_MEDIA_TYPE))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .header("Authorization", "Bearer $railwayToken")
        .build()
      apiClient.newCall(req).execute().use { resp ->
        val raw = resp.body?.string().orEmpty()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject()
        val status = obj.optString("status", "")
        if (!resp.isSuccessful || !obj.optBoolean("ok", false)) {
          return@withContext RailwayRemoteStartResult(
            ok = false,
            sessionId = obj.optString("sessionId", sessionId),
            errorMessage = obj.optString("message", "Cloud execution failed (HTTP ${resp.code})."),
            authError = status == "AUTH_ERROR",
            expiredError = status == "EXPIRED" || status == "SESSION_FAILED",
            languageTamper = status == "LANGUAGE_TAMPER",
            updateLink = obj.optString("updateLink", "").takeIf { it.isNotBlank() },
          )
        }
        RailwayRemoteStartResult(
          ok = true,
          sessionId = obj.optString("sessionId", sessionId),
        )
      }
    } catch (t: Throwable) {
      RailwayRemoteStartResult(
        ok = false,
        errorMessage = "Cannot reach Railway cloud server: ${t.localizedMessage ?: "Network error"}",
      )
    }
  }

  suspend fun pollRemoteLogs(
    runnerUrl: String,
    railwayToken: String,
    sessionId: String,
    afterOffset: Int,
  ): RailwayLogsPage = withContext(Dispatchers.IO) {
    val cleanBase = normalizeRunnerBaseUrl(runnerUrl)
    if (cleanBase.isEmpty()) {
      return@withContext RailwayLogsPage(ok = false, errorMessage = "Missing Railway runner URL.")
    }
    return@withContext try {
      val req = Request.Builder()
        .url("$cleanBase/session/logs?sessionId=$sessionId&after=$afterOffset")
        .get()
        .header("Accept", "application/json")
        .header("Authorization", "Bearer $railwayToken")
        .build()
      pollClient.newCall(req).execute().use { resp ->
        if (!resp.isSuccessful) {
          return@withContext RailwayLogsPage(ok = false, errorMessage = "Log poll HTTP ${resp.code}")
        }
        val obj = JSONObject(resp.body?.string().orEmpty())
        val arr = obj.optJSONArray("lines")
        val lines = buildList {
          if (arr != null) {
            for (i in 0 until arr.length()) {
              add(arr.optString(i, ""))
            }
          }
        }
        val hasExit = obj.has("exitCode") && !obj.isNull("exitCode")
        RailwayLogsPage(
          ok = obj.optBoolean("ok", true),
          running = obj.optBoolean("running", false),
          exitCode = if (hasExit) obj.optInt("exitCode") else null,
          nextOffset = obj.optInt("nextOffset", afterOffset + lines.size),
          lines = lines,
          waitingInput = obj.optBoolean("waitingInput", false),
          waitingPrompt = obj.optString("waitingPrompt", ""),
        )
      }
    } catch (t: Throwable) {
      RailwayLogsPage(
        ok = false,
        errorMessage = t.localizedMessage ?: "Log stream error",
      )
    }
  }

  suspend fun sendRemoteStdin(
    runnerUrl: String,
    railwayToken: String,
    sessionId: String,
    command: String,
  ): Boolean = withContext(Dispatchers.IO) {
    val cleanBase = normalizeRunnerBaseUrl(runnerUrl)
    if (cleanBase.isEmpty()) return@withContext false
    return@withContext try {
      val payload = JSONObject().apply {
        put("sessionId", sessionId)
        put("input", command)
      }.toString()
      val req = Request.Builder()
        .url("$cleanBase/session/stdin")
        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .header("Authorization", "Bearer $railwayToken")
        .build()
      pollClient.newCall(req).execute().use { it.isSuccessful }
    } catch (_: Throwable) {
      false
    }
  }

  suspend fun stopRemoteSession(
    runnerUrl: String,
    railwayToken: String,
    sessionId: String,
  ): Boolean = withContext(Dispatchers.IO) {
    val cleanBase = normalizeRunnerBaseUrl(runnerUrl)
    if (cleanBase.isEmpty()) return@withContext false
    return@withContext try {
      val payload = JSONObject().apply {
        put("sessionId", sessionId)
      }.toString()
      val req = Request.Builder()
        .url("$cleanBase/session/stop")
        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .header("Authorization", "Bearer $railwayToken")
        .build()
      pollClient.newCall(req).execute().use { it.isSuccessful }
    } catch (_: Throwable) {
      false
    }
  }

  suspend fun deleteRemoteAccounts(
    runnerUrl: String,
    railwayToken: String,
    sessionId: String,
  ): Boolean = withContext(Dispatchers.IO) {
    val cleanBase = normalizeRunnerBaseUrl(runnerUrl)
    if (cleanBase.isEmpty()) return@withContext false
    return@withContext try {
      val payload = JSONObject().apply {
        put("sessionId", sessionId)
      }.toString()
      val req = Request.Builder()
        .url("$cleanBase/session/delete-accounts")
        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json")
        .header("Authorization", "Bearer $railwayToken")
        .build()
      pollClient.newCall(req).execute().use { it.isSuccessful }
    } catch (_: Throwable) {
      false
    }
  }
}
