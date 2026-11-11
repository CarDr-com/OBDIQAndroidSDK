package com.cardr.cardrandroidsdk

import android.content.Context
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.MutableLiveData
import com.cardr.obdiqandroidsdk.VehicleEntries
import com.repairclub.repairclubsdk.coreobjects.FirmwareProgress
import com.repairclub.repairclubsdk.manager.RepairClubManager
import com.repairclub.repairclubsdk.models.ConnectionEntry
import com.repairclub.repairclubsdk.models.ConnectionStage
import com.repairclub.repairclubsdk.models.ConnectionState
import com.repairclub.repairclubsdk.models.DeviceItem
import com.repairclub.repairclubsdk.models.FirmwareReleaseType
import com.repairclub.repairclubsdk.models.ModuleItem
import com.repairclub.repairclubsdk.models.ResponseStatus
import com.repairclub.repairclubsdk.models.ScanProgressUpdate
import com.repairclub.repairclubsdk.models.VehicleEntry
import kotlinx.coroutines.SupervisorJob

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.roundToInt

class ConnectionManager(
    private val context: Context,
) {
    private companion object {
        const val SCAN_LOG_TAG = "CardrScanLog"
        const val SCAN_LOG_UPLOAD_INTERVAL_MS = 30_000L
        const val SCAN_LOG_LIMIT = 5_000
    }

    private val foundDevices = CopyOnWriteArrayList<DeviceItem>()
    private var timerStarted = false
    private var currentFirmwareVersion = ""
    private var connectedStatus = false
    private var disconnectionHandler: (() -> Unit)? = null
    var disconnectEmissionHandler: (() -> Unit)? = null
    private var repairClubManager: RepairClubManager? = null

    private var connectionHandler: ((connectionEntry: ConnectionEntry, connectionStage: ConnectionStage, connectionState: ConnectionState?) -> Unit)? =
        null
    private var connectionEntry: ConnectionEntry? = null
    private var latestConnectionStage: ConnectionStage? = null
    val connectionStates = mutableMapOf<ConnectionStage, ConnectionState>()

    var vehicleEntry: VehicleEntry? = null
    val dtcErrorCodeArray = CopyOnWriteArrayList<DTCResponseModel>()

    var isAlreadyConnected = false
    var appVersion: String = ""
    var appName: String = ""
    var vinNumber = ""
    var yearstr = ""
    var make = ""
    var model = ""
    var carName = ""
    var fuelType = ""
    var hardwareIdentifier = ""
    var isRedinessComplete = false
    var isMilOn: Boolean = false
    var scanID = ""
    var passFail = ""
    private val _progress = MutableLiveData<ScanProgressUpdate?>()
    private val _connectionState = MutableLiveData<ConnectionState?>()

    public val _emmissionList = MutableLiveData<ArrayList<EmissionRediness>?>()
    var connectionListner:ConnectionListner? = null
    var isProductionReady = false

    var variables:VariableData? = null
    // Coroutine scope for ConnectionManager (lifecycle-safe for SDK)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val scanLogs = CopyOnWriteArrayList<String>()
    private var scanLogUploadJob: Job? = null
    private var scanLogDebouncedUploadJob: Job? = null
    private var scanLogSession = 0L
    @Volatile
    private var isScanLogSessionActive = false

    private fun beginScanLogSession(trigger: String) {
        if (isScanLogSessionActive) {
            finishScanLogSession("restarted")
        }
        scanLogUploadJob?.cancel()
        scanLogSession += 1
        scanLogs.clear()
        isScanLogSessionActive = true
        appendScanLog("Session started trigger=$trigger")

        val session = scanLogSession
        scanLogUploadJob = scope.launch(Dispatchers.IO) {
            while (isActive && isScanLogSessionActive && session == scanLogSession) {
                delay(SCAN_LOG_UPLOAD_INTERVAL_MS)
                appendScanLog("30s heartbeat bufferedLogs=${scanLogs.size}")
                uploadScanLogs(session = session, finalUpload = false)
            }
        }
    }

    private fun ensureScanLogSession(trigger: String) {
        if (!isScanLogSessionActive) beginScanLogSession(trigger)
    }

    private fun appendScanLog(step: String) {
        if (!isScanLogSessionActive) return
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val entry = "$timestamp | $step"
        if (scanLogs.size >= SCAN_LOG_LIMIT) scanLogs.removeAt(0)
        scanLogs.add(entry)
        Log.d(SCAN_LOG_TAG, entry)
    }

    private fun finishScanLogSession(reason: String) {
        if (!isScanLogSessionActive) return
        appendScanLog("Session finished reason=$reason")
        scanLogUploadJob?.cancel()
        scanLogUploadJob = null
        scanLogDebouncedUploadJob?.cancel()
        scanLogDebouncedUploadJob = null
        val session = scanLogSession
        uploadScanLogs(session = session, finalUpload = true)
        isScanLogSessionActive = false
    }

    private fun recordOperation(
        step: String,
        uploadAfter: Boolean = false,
        vinOverride: String? = null
    ) {
        ensureScanLogSession("sdkOperation")
        appendScanLog(step)
        if (uploadAfter) queueScanLogUpload(vinOverride)
    }

    private fun queueScanLogUpload(vinOverride: String? = null) {
        val uploadVin = vinOverride?.takeIf { it.isNotBlank() } ?: vinNumber
        if (uploadVin.isBlank()) {
            appendScanLog("Operation log upload waiting for VIN")
            return
        }
        val session = scanLogSession
        scanLogDebouncedUploadJob?.cancel()
        scanLogDebouncedUploadJob = scope.launch(Dispatchers.IO) {
            delay(500)
            uploadScanLogs(session = session, finalUpload = false, vinOverride = uploadVin)
        }
    }

    private fun uploadScanLogs(
        session: Long,
        finalUpload: Boolean,
        retryCount: Int = 0,
        vinOverride: String? = null
    ) {
        if (session != scanLogSession || scanLogs.isEmpty()) return

        val payload = scanLogs.toList().joinToString(separator = "\n")
        val body = JSONObject().apply {
            put("scanId", scanID)
            put("vin", vinOverride?.takeIf { it.isNotBlank() } ?: vinNumber)
            put("log_array", payload)
        }.toString().toRequestBody("application/json; charset=utf-8".toMediaType())

        val request = Request.Builder()
            .url(getScanLogsURL(isProductionReady))
            .post(body)
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "application/json")
            .addHeader("access-token", variables?.access_token.orEmpty())
            .addHeader("server-key", variables?.server_key.orEmpty())
            .build()

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.e(SCAN_LOG_TAG, "Scan log upload failed final=$finalUpload", e)
                retryFinalScanLogUpload(session, finalUpload, retryCount)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    Log.d(SCAN_LOG_TAG, "Scan log upload completed code=${it.code} final=$finalUpload")
                    if (!it.isSuccessful) {
                        retryFinalScanLogUpload(session, finalUpload, retryCount)
                    }
                }
            }
        })
    }

    private fun retryFinalScanLogUpload(session: Long, finalUpload: Boolean, retryCount: Int) {
        if (!finalUpload || retryCount >= 1 || session != scanLogSession) return
        scope.launch(Dispatchers.IO) {
            delay(5_000)
            uploadScanLogs(session, finalUpload = true, retryCount = retryCount + 1)
        }
    }


    public fun initialize(patnerID:String,isProductionReady:Boolean = false,context: Context,connectionListner: ConnectionListner){
        scanID = ""
        this.isProductionReady = isProductionReady
        this.connectionListner = connectionListner
        getVariable(patnerID){
            if(it == null){
                return@getVariable
            }
            variables = it
            repairClubManager = RepairClubManager.getInstance()
            repairClubManager?.initialize(context)
            repairClubManager?.configureSDK(it.repairClubToken ?: "","OBDIQ ULTRA SDK Android",
                BuildConfig.SDK_VERSION,"support@cardr.com")
            subscribeToDisconnections()
            connectionListner.didScanForDevice(true)
        }


    }

    fun getVariable(patnerID: String,callback: (VariableData?) -> Unit) {

        val url = getVariableURL(isProductionReady)

        val request = Request.Builder()
            .url(url)
            .get()
            .addHeader("Content-Type", "application/json")
            .addHeader("partner-id", patnerID)
            .build()

        OkHttpClient().newCall(request).enqueue(object : Callback {

            override fun onFailure(call: Call, e: IOException) {
                callback(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string()

                if (body.isNullOrEmpty()) {
                    callback(null)
                    return
                }

                try {
                    val json = JSONObject(body)
                    val data = json.getJSONObject("data")

                    val variableData = VariableData(
                        id = data.optJSONObject("variable")?.optInt("id"),
                        isDeleted = data.optJSONObject("variable")?.optInt("is_deleted"),
                        recallToken = data.optJSONObject("variable")?.optString("recallToken", ""),
                        repairClubToken = data.optJSONObject("variable")?.optString("repairClubToken", ""),
                        autoAppUrl = data.optJSONObject("variable")?.optString("autoAppUrl", ""),
                        scan = data.optJSONObject("variable")?.optString("scan", ""),
                        nhtsaUrl = data.optJSONObject("variable")?.optString("nhtsaUrl", ""),
                        repairCost = data.optJSONObject("variable")?.optString("repairCost", ""),
                        recallApi = data.optJSONObject("variable")?.optString("recallApi", ""),
                        repairInfo = data.optJSONObject("variable")?.optString("repairInfo", ""),
                        createdAt = data.optJSONObject("variable")?.optString("createdAt", ""),
                        updatedAt = data.optJSONObject("variable")?.optString("updatedAt", ""),
                        scanUpdate = data.optJSONObject("variable")?.optString("scanUpdate", ""),
                        server_key = data.optJSONObject("partnerDetail")?.optString("server_key", ""),
                        access_token = data.optJSONObject("partnerDetail")?.optString("access_token", ""),
                    )
                    callback(variableData)
                } catch (e: Exception) {
                    callback(null)
                }
            }
        })
    }


    fun registerDisconnectionHandler(handler: () -> Unit) {
        disconnectionHandler = handler
    }

    fun registerConnectionHandler(handler: (connectionEntry: ConnectionEntry?, connectionStage: ConnectionStage, connectionState: ConnectionState?) -> Unit) {
        connectionHandler = handler
        println("Connection:: registerConnectionHandler")
    }


    public fun subscribeToDisconnections() {
        repairClubManager?.subscribeToDisconnections {
            appendScanLog("OBD disconnected")
            finishScanLogSession("disconnected")
            connectedStatus = false
            connectionStates.clear()
            latestConnectionStage = null
            connectionEntry = null
            isMilOn = false
            isAlreadyConnected = false
            disconnectionHandler?.invoke()
            println("Connection:: registerConnectionHandler - reset connection")

        }
        println("Connection:: subscribeToDisconnections")
    }

    public fun scanForDevice() {
        scanID = ""
        foundDevices.clear()
        timerStarted = false
        beginScanLogSession("scanForDevice")
        appendScanLog("Bluetooth device discovery started")
        repairClubManager?.returnDevices { devices ->
            appendScanLog("Device discovery callback count=${devices.size}")
            devices.forEach { device ->
                if (!foundDevices.contains(device)) {
                    foundDevices.add(device)
                    connectionListner?.didDevicesFetch(foundDevices)
                    println("Connection:: Device found - ${device.name} ${device.rssi}")
                    appendScanLog("Device found name=${device.name} rssi=${device.rssi}")
                    if (!timerStarted) {
                        timerStarted = true
                        appendScanLog("Closest-device selection timer started")
                        startSelectDeviceTimer()
                    }
                }
            }
        }
    }

    public  fun stopTroubleCodeScan() {
        appendScanLog("Trouble-code scan stop requested")
        repairClubManager?.stopTroubleCodeScan()
    }

    private fun startSelectDeviceTimer() {
        println("startSelectDeviceTimer ")
        Handler(Looper.getMainLooper()).postDelayed({
            selectAndConnectToClosestDevice()
        }, 1000)
    }

    private fun selectAndConnectToClosestDevice() {
        if (foundDevices.isEmpty()) {
            println("Connection:: No devices found")
            appendScanLog("No Bluetooth devices found")
            finishScanLogSession("no_devices_found")
            return
        }

        val closestDevice = foundDevices.minByOrNull { it.rssi } // Chooses lowest RSSI
        println("closestDevice "+closestDevice)
        appendScanLog("Connecting to selected device name=${closestDevice?.name} rssi=${closestDevice?.rssi}")
        closestDevice?.blePeripheral?.let { blePeripheral ->
            repairClubManager?.connectTo(closestDevice) { connectionEntry, connectionStage, connectionState ->
                repairClubManager?.stopScanning()
                timerStarted = false
                handleConnectionUpdates(connectionEntry, connectionStage, connectionState)

            }
        }
    }

    private fun handleConnectionUpdates(
        connectionEntry: ConnectionEntry,
        connectionStage: ConnectionStage,
        connectionState: ConnectionState?
    ) {
        appendScanLog("Connection stage=$connectionStage state=${connectionState.toScanLogLabel()}")
        if (connectionState != null) {
            connectionStates[connectionStage] = connectionState
        }
        this.connectionEntry = connectionEntry
        connectionHandler?.invoke(connectionEntry, connectionStage, connectionState)
        connectionListner?.didCheckScanStatus(connectionStage.name)
        when (connectionStage) {
            ConnectionStage.DEVICE_HANDSHAKE -> {
                println("Connection:: DEVICE_HANDSHAKE - $connectionState")
                when (connectionState){
                    ConnectionState.COMPLETED ->{
                        connectionEntry.deviceItem?.let { device ->
                            hardwareIdentifier = device.hardwareIdentifier ?: device.deviceIdentifier
                        }

                    }

                    else -> {}
                }

                this.connectedStatus = connectionState == ConnectionState.COMPLETED
            }

            ConnectionStage.MAIN_BUS_FOUND -> {
                println("Connection:: mainBusFound - $connectionState")

            }

            ConnectionStage.VIN_RECEIVED -> {
                println("Connection:: vinReceived - $connectionState")

                if (connectionState == ConnectionState.COMPLETED) {
                    vinNumber = connectionEntry.vin ?: ""
                    appendScanLog("VIN received present=${vinNumber.isNotBlank()}")

                    timer.cancel()
                    // Stop timer and stop to open No vin screen
                } else if (connectionState is ConnectionState.FAILED) {
                    // start 40 sec timer after complete

                    timer.start()
                }
            }

            ConnectionStage.VEHICLE_DECODED -> {
                println("Connection:: vehicleDecoded - $connectionState ${connectionEntry.vehicleEntry}")

//                if(connectionState is ConnectionState.FAILED){
//                    repairClubManager?.supplyVehicleInformation("WDDLJ7DB3CA019130",vehicleEntry = null)
//                }else{
//                    connectionEntry.vehicleEntry?.let { vehicleEntry ->
//                        this.vehicleEntry = vehicleEntry
//
//                        carName = vehicleEntry.shortDescription
//                        yearstr = vehicleEntry.yearString
//                        make = vehicleEntry.make
//                        model = vehicleEntry.model
//                        isAlreadyConnected = true
//                        val entry = VehicleEntries()
//                        entry.VIN = vehicleEntry.VIN
//                        entry.shortDescription = vehicleEntry.shortDescription
//                        entry.make = vehicleEntry.make
//                        entry.model = vehicleEntry.model
//                        entry.description = vehicleEntry.description
//                        entry.engine = vehicleEntry.engine
//                        entry.year = vehicleEntry.year
//                        entry.yearString = vehicleEntry.yearString
//                        entry.vehiclePowertrainType = vehicleEntry.vehiclePowertrainType.toString()
//                        connectionListner?.didFetchVehicalInfo(entry)
//                    }
//                    getDeviceFirmwareVersion()
//                }

                connectionEntry.vehicleEntry?.let { vehicleEntry ->
                    this.vehicleEntry = vehicleEntry

                    carName = vehicleEntry.shortDescription
                    yearstr = vehicleEntry.yearString
                    make = vehicleEntry.make
                    model = vehicleEntry.model
                    isAlreadyConnected = true
                    val entry = VehicleEntries()
                    entry.VIN = vehicleEntry.VIN
                    entry.shortDescription = vehicleEntry.shortDescription
                    entry.make = vehicleEntry.make
                    entry.model = vehicleEntry.model
                    entry.description = vehicleEntry.description
                    entry.engine = vehicleEntry.engine
                    entry.year = vehicleEntry.year
                    entry.yearString = vehicleEntry.yearString
                    entry.vehiclePowertrainType = vehicleEntry.vehiclePowertrainType.toString()
                    connectionListner?.didFetchVehicalInfo(entry)
                    appendScanLog("Vehicle decoded year=${vehicleEntry.yearString} make=${vehicleEntry.make} model=${vehicleEntry.model}")
                }
                getDeviceFirmwareVersion()
            }

            ConnectionStage.CONFIG_DOWNLOADED -> {
                println("Connection:: configDownloaded - $connectionState")
                CoroutineScope(Dispatchers.Main).launch {
                    // connectionListner?.isReadyForScan(true,true)

                }
            }

            ConnectionStage.BUS_SYNCED_TO_CONFIG -> {
                println("Connection:: busSyncedToConfig - $connectionState")
                CoroutineScope(Dispatchers.Main).launch {
                    if(connectionState == ConnectionState.COMPLETED){
                        connectionListner?.isReadyForScan(true,false)
                    }else{
                        connectionListner?.isReadyForScan(true,true)

                    }
                }
            }

            ConnectionStage.MIL_CHECKING -> {
                println("Connection:: milChecking - $connectionState")
                if (!isMilOn) {
                    if (connectionState == ConnectionState.COMPLETED && connectionEntry.milOn != null) {
                        isMilOn = connectionEntry.milOn ?: false

                    }
                }
               val milcheck = when (isMilOn) {
                    true -> "1"
                    false -> "0"
               }
                connectionListner?.didFetchMil(milcheck)
            }

            else -> {
                // Handle other stages
            }
        }
    }

    private fun ConnectionState?.toScanLogLabel(): String = when (this) {
        null -> "null"
        ConnectionState.COMPLETED -> "COMPLETED"
        ConnectionState.STARTED -> "STARTED"
        ConnectionState.NOT_STARTED -> "NOT_STARTED"
        is ConnectionState.FAILED -> "FAILED"
        is ConnectionState.MANUALLY_ENTERED -> "MANUALLY_ENTERED"
        else -> this::class.java.simpleName
    }



    var noVinFunction = openNoVin()

    private val timer = object : CountDownTimer(40000, 1000) {
        override fun onTick(millisUntilFinished: Long) {
        }

        override fun onFinish() {
            // do something
            noVinFunction?.let { it() }

        }
    }

    private fun openNoVin(): (() -> Unit)? = null

    public fun startScan() {
        scanID = ""
        ensureScanLogSession("startScan")
        appendScanLog("DTC scan requested")
        timer.cancel()
        if (connectionStates[ConnectionStage.CONFIG_DOWNLOADED] is ConnectionState.FAILED) {
            appendScanLog("Starting generic scan because config download failed")
            startGenericScan()
        }
        if (connectionStates[ConnectionStage.BUS_SYNCED_TO_CONFIG] == ConnectionState.COMPLETED) {
            appendScanLog("Starting advanced scan because bus sync completed")
            startAdvancedScan()
        } else if (connectionStates[ConnectionStage.BUS_SYNCED_TO_CONFIG] is ConnectionState.FAILED) {
            appendScanLog("Starting generic scan because bus sync failed")
            startGenericScan()
        } else if (connectionStates[ConnectionStage.CONFIG_DOWNLOADED] !is ConnectionState.FAILED) {
            appendScanLog("Scan could not start because connection configuration is not ready")
        }
    }

    fun startAdvancedScan() {
        appendScanLog("Advanced trouble-code scan API invoked")
        repairClubManager?.startTroubleCodeScan(true) {
            scope.launch(Dispatchers.Main) {
                setProgressValue(it)
            }
        }
    }

    fun startGenericScan() {
        appendScanLog("Generic trouble-code scan API invoked")
        repairClubManager?.startTroubleCodeScan(false) {
            scope.launch(Dispatchers.Main) {
                setProgressValue(it)
            }
        }
    }

    fun setProgressValue(value: ScanProgressUpdate?) {
        // _progress.value = value
        value?.let { handleScanProgressUpdate(it) }
    }

    private fun handleScanProgressUpdate(update: ScanProgressUpdate) {
        when (update) {
            is ScanProgressUpdate.ScanStarted -> {
                appendScanLog("Scan progress=started")
                connectionListner?.didUpdateProgress("ScanStarted","")
            }

            is ScanProgressUpdate.ModuleScanningUpdate -> {
                appendScanLog("Scan progress=module_scanning")
                connectionListner?.didUpdateProgress("ModuleScanningUpdate","")

            }

            is ScanProgressUpdate.ModulesUpdate -> {
                appendScanLog("Scan progress=modules_updated moduleCount=${update.modules.size}")
                connectionListner?.didUpdateProgress("DTC Scan update - ModulesUpdate, Number of Modules: ${update.modules.size}","")
            }

            is ScanProgressUpdate.ProgressUpdate -> {

                val progressPercent = (update.progress * 100).toInt()
                appendScanLog("Scan progress=$progressPercent%")
                connectionListner?.didUpdateProgress("ProgressUpdate","${progressPercent}")
            }

            is ScanProgressUpdate.ScanFailed -> {
                appendScanLog("Scan failed errors=${update.errors}")
                connectionListner?.didUpdateProgress("Scanning:: DTC Scan update - ScanFailed - ${update.errors}","")
                finishScanLogSession("scan_failed")
            }

            is ScanProgressUpdate.ScanSucceeded -> {
                appendScanLog("Scan succeeded moduleCount=${update.modules.size}")
                connectionListner?.didUpdateProgress("ScanSucceeded","")

                repairClubManager?.stopTroubleCodeScan()
                // Copy the modules list to avoid concurrent modification during sorting
                val modulesCopy = update.modules.toList()

                val responseOrder = mapOf(
                    ResponseStatus.RESPONDED to 1,
                    ResponseStatus.AWAITING_DECODE to 2,
                    ResponseStatus.DID_NOT_RESPOND to 3,
                    ResponseStatus.UNKNOWN to 4
                )

                val sortedModules = modulesCopy.sortedWith(Comparator { module1, module2 ->
                    val module1Name = module1.name ?: ""
                    val module2Name = module2.name ?: ""
                    val module1ResponseOrder = responseOrder[module1.responseStatus] ?: Int.MAX_VALUE
                    val module2ResponseOrder = responseOrder[module2.responseStatus] ?: Int.MAX_VALUE
                    val module1Codes = module1.codes.orEmpty()
                    val module2Codes = module2.codes.orEmpty()

                    when {
                        module1Name.contains("Generic Codes") -> return@Comparator -1
                        module2Name.contains("Generic Codes") -> return@Comparator 1
                        module1ResponseOrder < module2ResponseOrder -> return@Comparator -1
                        module1ResponseOrder > module2ResponseOrder -> return@Comparator 1
                        module1Codes.isNotEmpty() && module2Codes.isEmpty() -> return@Comparator -1
                        module1Codes.isEmpty() && module2Codes.isNotEmpty() -> return@Comparator 1
                        else -> module1Name.compareTo(module2Name)
                    }
                })
                handleResponse(sortedModules)

            }
        }
    }

    fun handleResponse(modules: List<ModuleItem>) {
        appendScanLog("Processing scan response moduleCount=${modules.size}")
        dtcErrorCodeArray.clear()

        scope.launch(Dispatchers.IO) {
            val dtcErrorCodeList = mutableListOf<DTCResponseModel>()

            val distinctModules = modules.distinctBy { it.name ?: "" }

            distinctModules.forEach { module ->
                val moduleName = module.name ?: ""

                val dtcResponse = DTCResponseModel().apply {
                    id = module.id
                    this.moduleName = moduleName
                    responseStatus = module.responseStatus.toString()
                    identifier = module.identifier
                }

                val codesList = module.codes
                    .orEmpty()
                    .distinctBy { it.code ?: "" }
                    .map { code ->
                        DTCResponse(
                            code.code ?: "",
                            code.description ?: "",
                            code.statusesDescription
                        ).apply {
                            this.name = moduleName
                        }
                    }

                dtcResponse.dtcCodeArray = ArrayList(codesList)
                dtcErrorCodeList.add(dtcResponse)
            }

            withContext(Dispatchers.Main) {
                dtcErrorCodeArray.clear()
                dtcErrorCodeArray.addAll(
                    dtcErrorCodeList.distinctBy { it.moduleName }
                )
                connectionListner?.didReceivedCode(dtcErrorCodeArray)
                appendScanLog("Scan response processed uniqueModules=${dtcErrorCodeArray.size} dtcCount=${dtcErrorCodeArray.sumOf { it.dtcCodeArray.size }}")
                callScanApi()

            }

        }

    }



    fun callScanApi() {
        if (vinNumber.isEmpty()) {
            Log.e("callScanApi", "VIN number is empty")
            appendScanLog("Final scan API skipped because VIN is empty")
            finishScanLogSession("missing_vin")
            return
        }

        appendScanLog("Final scan API request started")

        val dtcArr = dtcErrorCodeArray.flatMap { model ->
            model.dtcCodeArray.map { dtc ->
                val (category, _, subCategory) = separateArrays(dtc, model.moduleName)
                mapOf(
                    "dtc_status" to dtc.status,
                    "dtc_code" to dtc.dtcErrorCode,
                    "dtc_desc" to dtc.desc,
                    "modulename" to model.moduleName,
                    "category_name" to category,
                    "sub_category_name" to subCategory,
                    "category_id" to 1,
                    "sub_category_id" to 1
                )
            }
        }

        val (genericCount, oemCount) = dtcErrorCodeArray.partition {
            it.moduleName.contains("generic", ignoreCase = true) ||
                    it.moduleName.contains("standard", ignoreCase = true)
        }.let { (generic, oem) -> generic.sumOf { it.dtcCodeArray.size } to oem.sumOf { it.dtcCodeArray.size } }

        val uniqueControllerArr = dtcErrorCodeArray
            .filter { it.responseStatus == ResponseStatus.RESPONDED.name }
            .map { it.moduleName }
            .filterNot { it.lowercase().contains("generic", ignoreCase = true) || it.lowercase().contains("standard", ignoreCase = true) }
            .distinct()

        val milcheck = when (isMilOn) {
            true -> "1"
            false -> "0"
        }

        val parm = mapOf(
            "modules" to uniqueControllerArr,
            "vin_number" to vinNumber,
            "count_generic" to genericCount,
            "odometer" to "",
            "milcheck" to milcheck,
            "scan_date" to getCurrentDateFormatted(),
            "version_firmware" to currentFirmwareVersion,
            "appVersion" to "",
            "count_oem" to oemCount,
            "year" to yearstr,
            "make" to make,
            "model" to model,
            "device_type" to "SDK Android",
            "serial_number" to hardwareIdentifier,
            "dtc_codes" to dtcArr,
        )


        val parameters = JSONObject().apply {
            parm.forEach { (key, value) ->
                when (value) {
                    is List<*> -> put(key, JSONArray(value)) // Convert lists to JSONArray
                    else -> put(key, value) // Put other values directly
                }
            }
        }


        val request = Request.Builder()
            .url(getBaseURL(isProductionReady) + variables?.scan)
            .post(RequestBody.create("application/json".toMediaTypeOrNull(), parameters.toString()))
            .addHeader("Content-Type", "application/json")
            .addHeader("access-token", variables?.access_token ?: "")
            .addHeader("server-key", variables?.server_key ?: "")
            .build()

        OkHttpClient().newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.e("callScanApi", "API Call failed: ${e.localizedMessage}")
                appendScanLog("Final scan API failed error=${e.localizedMessage}")
                finishScanLogSession("scan_api_failure")
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val responseBody = it.body?.string().orEmpty()
                    val returnedScanId = runCatching {
                        JSONObject(responseBody).optJSONObject("data")?.optString("id").orEmpty()
                    }.getOrDefault("")
                    if (it.isSuccessful && returnedScanId.isNotEmpty()) {
                        scanID = returnedScanId
                        appendScanLog("Final scan API succeeded scanId=$scanID")
                        connectionListner?.didReadyForRepairInfo(true)
                        finishScanLogSession("completed")
                    } else {
                        appendScanLog("Final scan API returned code=${it.code} scanIdPresent=${returnedScanId.isNotEmpty()}")
                        finishScanLogSession("scan_api_error")
                    }
                }
            }
        })
    }


    var recallResponse: RecallResponse? = null
    fun getRecallOldApi(
        make: String,
        model: String,
        year: String,
        callback: (RecallResponse?) -> Unit
    ) {
        recordOperation("getRecallOldApi started make=$make model=$model year=$year")
        val url = "${variables?.nhtsaUrl}${variables?.recallApi}?make=$make&model=$model&modelYear=$year"

        val request = Request.Builder()
            .url(url)
            .get()
            .addHeader("Content-Type", "application/json")
            .addHeader("Authorization", variables?.recallToken ?: "")
            .addHeader("App-Type", "OBD SDK")
            .addHeader("access-token", variables?.access_token ?: "")
            .addHeader("server-key", variables?.server_key ?: "")
            .build()

        OkHttpClient().newCall(request).enqueue(object : Callback {

            override fun onFailure(call: Call, e: IOException) {
                Log.e("RecallAPI", "Failed: ${e.message}")
                recordOperation("getRecallOldApi callback=failure error=${e.message}", uploadAfter = true)
                callback(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string()
                if (body.isNullOrEmpty()) {
                    Log.e("RecallAPI", "Empty response")
                    recordOperation("getRecallOldApi callback=empty_response code=${response.code}", uploadAfter = true)
                    callback(null)
                    return
                }

                try {
                    val json = JSONObject(body)
                    val parsed = parseRecallResponse(json)

                    // Sort by date DESC
                    parsed.results
                        .filter { it.recallDate() != null }          // remove null dates (same as guard)
                        .sortedByDescending { it.recallDate() }      // sort by date descending
                    recordOperation("getRecallOldApi callback=success recallCount=${parsed.results.size}", uploadAfter = true)
                    callback(parsed)
                } catch (e: Exception) {
                    Log.e("RecallAPI", "JSON error: ${e.message}")
                    recordOperation("getRecallOldApi callback=parse_failure error=${e.message}", uploadAfter = true)
                    callback(null)
                }
            }
        })
    }


   public  fun getRecallByVin(
        vin: String,
        callback: (RecallResponse?) -> Unit
    ) {
        recordOperation("getRecallByVin started vinPresent=${vin.isNotBlank()}")
        val url = variables?.autoAppUrl + vin
       recallResponse = null
        val request = Request.Builder()
            .url(url)
            .get()
            .addHeader("Content-Type", "application/json")
            .addHeader("Authorization", variables?.recallToken ?: "")
            .addHeader("App-Type", "ReactApp")
            .addHeader("access-token", variables?.access_token ?: "")
            .addHeader("server-key", variables?.server_key ?: "")
            .build()

        OkHttpClient().newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.e("RecallAPI_VIN", "Error: ${e.message}")
                recordOperation("getRecallByVin callback=failure error=${e.message}", uploadAfter = true, vinOverride = vin)
                callback(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val body = response.body?.string()
                if (body.isNullOrEmpty()) {
                    recordOperation("getRecallByVin callback=empty_response code=${response.code}", uploadAfter = true, vinOverride = vin)
                    callback(null)
                    return
                }

                try {
                    val json = JSONObject(body)
                    val parsed = parseRecallResponse(json)

                    // Filter only Safety Recalls (V)
                    val filtered = parsed.results.filter { it.isSafetyRecall() }

                    parsed.results = filtered.toMutableList()

                    // Sort DESC
                    parsed.results
                        .filter { it.recallDate() != null }          // remove null dates (same as guard)
                        .sortedByDescending { it.recallDate() }      // sort by date descending

                    recallResponse = parsed
                    postOBDData({_,_ ->
                        recordOperation("getRecallByVin postOBDData callback received", uploadAfter = true, vinOverride = vin)
                    })
                    recordOperation("getRecallByVin callback=success safetyRecallCount=${parsed.results.size}", uploadAfter = true, vinOverride = vin)
                    callback(parsed)

                } catch (e: Exception) {
                    Log.e("RecallAPI_VIN", "JSON parse error: ${e.message}")
                    recordOperation("getRecallByVin callback=parse_failure error=${e.message}", uploadAfter = true, vinOverride = vin)
                    callback(null)
                }
            }
        })
    }


    fun parseRecallResponse(json: JSONObject): RecallResponse {
        recordOperation("parseRecallResponse started format=${if (json.has("openRecalls")) "new" else "old"}")
        val response = RecallResponse()

        if (json.has("openRecalls")) {
            // NEW API
            response.vin = json.optString("vin")
            response.year = json.optString("year")
            response.makeName = json.optString("makeName")
            response.modelName = json.optString("modelName")
            response.styleName = json.optString("styleName")
            response.sourceIdentifier = json.optString("sourceIdentifier")
            response.storeIdentifier = json.optString("storeIdentifier")
            response.vehicleNotes = json.optString("vehicleNotes")

            val arr = json.optJSONArray("openRecalls")
            response.results = parseRecallResults(arr)
        } else {
            // OLD API
            val arr = json.optJSONArray("results")
            response.results = parseRecallResults(arr)
        }
        recordOperation("parseRecallResponse completed recallCount=${response.results.size}", uploadAfter = true)
        return response
    }

    fun parseRecallResults(arr: JSONArray?): MutableList<RecallResult> {
        recordOperation("parseRecallResults started itemCount=${arr?.length() ?: 0}")
        val list = mutableListOf<RecallResult>()
        if (arr == null) {
            recordOperation("parseRecallResults completed itemCount=0", uploadAfter = true)
            return list
        }

        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i)

            val result = if (item.has("nhtsaCampaignNumber")) {
                parseNewApiRecall(item)
            } else {
                parseOldApiRecall(item)
            }

            list.add(result)
        }
        recordOperation("parseRecallResults completed itemCount=${list.size}", uploadAfter = true)
        return list
    }


    fun parseOldApiRecall(json: JSONObject): RecallResult {
        recordOperation("parseOldApiRecall started")
        val result = RecallResult(
        Manufacturer = json.optString("Manufacturer"),
        NHTSACampaignNumber = json.optString("NHTSACampaignNumber"),
        NHTSAActionNumber = json.optString("NHTSAActionNumber"),
        ReportReceivedDate = json.optString("ReportReceivedDate"),
        Component = json.optString("Component"),
        Summary = json.optString("Summary"),
        Consequence = json.optString("Consequence"),
        Remedy = json.optString("Remedy"),
        Notes = json.optString("Notes"),
        ModelYear = json.optString("ModelYear"),
        Make = json.optString("Make"),
            Model = json.optString("Model")
        )
        recordOperation("parseOldApiRecall completed", uploadAfter = true)
        return result
    }


    fun parseNewApiRecall(json: JSONObject): RecallResult {
        recordOperation("parseNewApiRecall started")
        val result = RecallResult(
        status = json.optString("status"),
        noRemedy = json.optBoolean("noRemedy"),
        recallTypeCode = json.optString("recallTypeCode"),
        nhtsaCampaignNumber = json.optString("nhtsaCampaignNumber"),
        mfgCampaignNumber = json.optString("mfgCampaignNumber"),
        bulletinNumber = json.optString("bulletinNumber"),
        componentDescription = json.optString("componentDescription"),
        subject = json.optString("subject"),
        emissionsRelated = json.optBoolean("emissionsRelated"),
        mfgName = json.optString("mfgName"),
        mfgText = json.optString("mfgText"),
        defectSummary = json.optString("defectSummary"),
        consequenceSummary = json.optString("consequenceSummary"),
        correctiveSummary = json.optString("correctiveSummary"),
        recallNotes = json.optString("recallNotes"),
        fmvss = json.optString("fmvss"),
        stopSale = json.optString("stopSale"),
        nhtsaRecallDate = json.optString("nhtsaRecallDate"),
            vehicleRecallUuid = json.optString("vehicleRecallUuid")
        )
        recordOperation("parseNewApiRecall completed", uploadAfter = true)
        return result
    }


    fun getCurrentDateFormatted(): String {
        val currentDate = Date()
        val dateFormatter = SimpleDateFormat("MM-dd-yyyy h:mm a", Locale.getDefault())
        return dateFormatter.format(currentDate)
    }



    fun separateArrays(): Pair<List<DTCResponse>, List<DTCResponse>> {
        recordOperation("separateArrays started moduleCount=${dtcErrorCodeArray.size}")
        val activeStatusArray = ArrayList<DTCResponse>()
        val otherStatusArray = ArrayList<DTCResponse>()
        dtcErrorCodeArray.forEach { model ->
            model.dtcCodeArray.forEach { response ->
                response.name = model.moduleName
                response.section = getResponseFromJSON(model.moduleName)
                if (response.status?.lowercase() == "active" || response.status?.lowercase() == "current" ||
                    response.status?.lowercase() == "permanent" || response.status?.lowercase() == "warning light" ||
                    response.status?.lowercase()?.contains("confirmed") == true
                ) {
                    activeStatusArray.add(response)
                } else {
                    otherStatusArray.add(response)
                }
            }

        }


        if (otherStatusArray.isEmpty()) {
//        hideHistoryViews()
        }
        if (activeStatusArray.isEmpty()) {
//        hideSafetyViews()
        }
        //        var activeArray = appDelegate.dtcErrorCodeArray.filter { $0.status.lowercased() == "active" || $0.status.lowercased() == "current" || $0.status.lowercased() == "current" }
        //        let otherStatusArray = appDelegate.dtcErrorCodeArray.filter { $0.status.lowercased() != "active" }
        val result = Pair(activeStatusArray, otherStatusArray)
        recordOperation(
            "separateArrays completed activeCount=${activeStatusArray.size} otherCount=${otherStatusArray.size}",
            uploadAfter = true
        )
        return result
    }

    fun separateArrays(response: DTCResponse, moduleName: String): Triple<String, String, String> {
        recordOperation("separateArrays(DTC) started module=$moduleName status=${response.status}")
        val cat = getResponseFromJSON(msg = moduleName)
        val result = if (response.status.lowercase() in listOf("active", "current", "permanent", "warning light") ||
            response.status.lowercase().contains("confirmed")) {
            Triple("Attention", "", cat)
        } else {
            Triple("INFORMATIONAL", "INFORMATIONAL", cat)
        }
        recordOperation("separateArrays(DTC) completed category=${result.first} subCategory=${result.third}", uploadAfter = true)
        return result
    }


    data class Section(
        var section: String = "",
        val dtcCodeArray: ArrayList<DTCResponse> = arrayListOf()
    )

    val sampleMap = mapOf(
        "modgenericule" to "Performance & Compliance",
        "generic codes" to "Other & Non Categorized",
        "electric power steering" to "Safety & Operability",
        "drive door motor" to "Comfort & Convenience"
    )

    fun getResponseFromJSON(msg: String): String {
        recordOperation("getResponseFromJSON started module=$msg")
        var value = "Other & Non Categorized"
        if (sampleMap.isNotEmpty()) {
            value = sampleMap[msg] ?: "Other & Non Categorized"
        }
        recordOperation("getResponseFromJSON completed category=$value", uploadAfter = true)
        return value

    }


    public fun disconnectOBD() {
        recordOperation("disconnectOBD started")
        emissionList.clear()
        dtcErrorCodeArray.clear()
         warmUpCyclesSinceCodesCleared = 0.0
         warmUpCyclesSinceCodesClearedstr = "-"

         distanceSinceCodesCleared = 0
         distanceSinceCodesClearedstr = "-"

         timeSinceTroubleCodesCleared = 0
         timeSinceTroubleCodesClearedstr = "-"

         timeRunWithMILOn = 0
         timeRunWithMILOnstr = "-"
        repairClubManager?.stopTroubleCodeScan()
        repairClubManager?.disconnectFromDevice()
        appendScanLog("disconnectOBD completed")
        finishScanLogSession("disconnect_completed")
        scanID = ""
    }


    //MARK  Firmware update code below

    public fun updateFirmWare(reqVersion: String, reqReleaseLevel: FirmwareReleaseType?, callback: (Double?, Boolean?) -> Unit) {
        recordOperation("updateFirmWare started requestedVersion=$reqVersion releaseType=$reqReleaseLevel")
        repairClubManager?.startDeviceFirmwareUpdate(reqVersion,reqReleaseLevel,{
            recordOperation("updateFirmWare progress callback=$it", uploadAfter = true)
            callback.invoke(it,null)
        },{
            val completed = it.getOrNull()
            recordOperation("updateFirmWare completion callback result=$completed success=${it.isSuccess}", uploadAfter = true)
            callback.invoke(null,completed)
        })
    }

    public fun getDeviceFirmwareVersion(): Result<String?>? {
        recordOperation("getDeviceFirmwareVersion started")
        val result = repairClubManager?.getDeviceFirmwareVersion()
        currentFirmwareVersion = result?.getOrNull().orEmpty()
        recordOperation(
            "getDeviceFirmwareVersion completed success=${result?.isSuccess == true} versionPresent=${currentFirmwareVersion.isNotBlank()}",
            uploadAfter = true
        )
        return result
    }


    public  fun stopDeviceFirmwareUpdate() {
        repairClubManager?.stopDeviceFirmwareUpdate()
    }


    public fun subscribeToFirmwareVersionChanges(completionCallback: (String, String) -> Unit) {
        repairClubManager?.subscribeToFirmwareVersionChanges { s, s2 ->
            completionCallback.invoke(s, s2)
        }
    }

    public fun subscribeToFirmwareProgress(
        completionCallback: (FirmwareProgress) -> Unit,
        progressUpdate: (Double) -> Unit
    ) {
        repairClubManager?.subscribeToFirmwareProgress {
            progressUpdate.invoke(completionPercentageText(it))
            completionCallback.invoke(it)
        }
    }

   suspend fun getNewestAvailableFirmwareVersion(): Result<String?> {
        recordOperation("getNewestAvailableFirmwareVersion started")
        val result = runCatching {
            suspendCancellableCoroutine<String?> { continuation ->

                repairClubManager?.getFirmwareLatestVersionDetails { result ->

                    if (continuation.isActive) {
                        continuation.resumeWith(
                            result.map { it.version }
                        )
                    }
                } ?: run {
                    if (continuation.isActive) {
                        continuation.resume(null)
                    }
                }
            }
        }
        recordOperation(
            "getNewestAvailableFirmwareVersion completed success=${result.isSuccess} versionPresent=${result.getOrNull()?.isNotBlank() == true}",
            uploadAfter = true
        )
        return result
    }

    private fun completionPercentageText(progress: FirmwareProgress): Double {
        val currentBlockNumber = progress.currentBlockNumber.toDouble()
        val currentBlockChunkTotal = progress.currentBlockChunkTotal.toDouble()
        val currentBlockCurrentChunkNumber = progress.currentBlockCurrentChunkNumber.toDouble()
        val blockTotal = progress.blockTotal.toDouble()
        /*     var completionPercentageTextValue = 0.0
             // Avoid division by zero
             if (blockTotal > 0 || currentBlockChunkTotal > 0) else {
                 completionPercentageTextValue = 0.0
             }*/

        // Calculate total chunks so far
        val totalChunksSoFar =
            (currentBlockNumber * currentBlockChunkTotal) + currentBlockCurrentChunkNumber
        // Calculate total chunks overall
        val totalChunksOverall = blockTotal * currentBlockChunkTotal
        // Ensure totalChunksOverall is greater than 0 to avoid division by zero
        return if (totalChunksOverall > 0) {
            val completionPercentage = (totalChunksSoFar / totalChunksOverall) * 100
            completionPercentage
        } else {
            0.00
        }
    }


    //Emission Rediness
    val emissionList = ArrayList<EmissionRediness>()
    public fun getEmissionMonitors(callback: (List<EmissionRediness>) -> Unit) {
        recordOperation("getEmissionMonitors started")
        isRedinessComplete = false
        emissionList.clear()
        repairClubManager?.subscribeToMonitors {
            if (it.isSuccess) {
                recordOperation("getEmissionMonitors callback=success monitorCount=${it.getOrNull()?.size ?: 0}")
                if (emissionList.isEmpty() || emissionList.size < 5) {
                    emissionList.clear()


                    it.getOrNull()?.forEach { monitor ->
                        Log.d("getEmissionRediness", "getEmissionRediness: $monitor")
                        val avail = monitor.readinessStatus?.first() ?: false
                        if (avail) {
                            emissionList.add(
                                EmissionRediness(
                                    name = monitor.valueName,
                                    description = monitor.description,
                                    available = monitor.readinessStatus?.first() ?: false,
                                    complete = monitor.readinessStatus?.last() ?: false
                                )
                            )
                        }
                    }
                } else {

                    repairClubManager?.endRequestMonitorsTimer()
                    disconnectEmissionHandler?.invoke()
                    isRedinessComplete = true
                }


                CoroutineScope(Dispatchers.Main).launch {
                    emissionList.removeAll { it.name.contains("MIL") }
                    //val checkPassFail = checkPassFailEmission()
                    // emissionList.map { it.finalstatus = checkPassFail }
                    postOBDData {_,_ ->
                        recordOperation("getEmissionMonitors postOBDData callback received", uploadAfter = true)
                    }
                    recordOperation("getEmissionMonitors callback delivered readinessCount=${emissionList.size}", uploadAfter = true)
                    callback.invoke(emissionList)

                }

            } else if (it.isFailure) {
                recordOperation("getEmissionMonitors callback=failure error=${it.exceptionOrNull()?.message}", uploadAfter = true)
            }
        }


    }

    fun checkPassFailEmission(): String {
        recordOperation("checkPassFailEmission started readinessCount=${emissionList.size} fuelType=$fuelType")
        val nonComplete = emissionList.filter { !it.complete }
        if (emissionList.isEmpty() || emissionList.size <= 5){
            passFail = ""
            recordOperation("checkPassFailEmission completed result=not_available", uploadAfter = true)
            return ""
        }
        if(fuelType == "Gasoline"){
            val name = nonComplete.filter{it.name == "Evaporative System"}
            passFail = if(nonComplete.size == 1 && !name.isEmpty()){
                "PASS"
            }else if(nonComplete.size == 1 && name.isEmpty()){
                "FAIL"
            }else if(nonComplete.size > 1){
                "FAIL"
            }else{
                "PASS"
            }
        }else{
            val name = nonComplete.filter{it.name.contains("EGR/VVT System") || it.name.contains("NMHC Catalyst")}
            passFail = if(nonComplete.size >= 1 && name.isEmpty()){
                "FAIL"
            }else if(nonComplete.size == 2 && name.size == 2){
                "PASS"
            }else if(nonComplete.size == 1 && name.size == 1){
                "PASS"
            }else if(nonComplete.size > 2){
                "FAIL"
            }else{
                "PASS"
            }
        }
        recordOperation("checkPassFailEmission completed result=$passFail incompleteCount=${nonComplete.size}", uploadAfter = true)
        return passFail
    }




    var warmUpCyclesSinceCodesCleared = 0.0
    var warmUpCyclesSinceCodesClearedstr = "-"

    var distanceSinceCodesCleared = 0
    var distanceSinceCodesClearedstr = "-"

    var timeSinceTroubleCodesCleared = 0
    var timeSinceTroubleCodesClearedstr = "-"

    var timeRunWithMILOn = 0
    var timeRunWithMILOnstr = "-"

    public  fun getRecentCodeReset(callbackWarupCycle: (String) -> Unit,callbackDistanceSinceCodeCleared: (String) -> Unit,callbackTimeSinceCodeCleared: (String) -> Unit,callbackTimeRunWithMilOn: (String) -> Unit){
        recordOperation("getRecentCodeReset started")
        clearCodesReset()
        warm_up_cycles_since_codes_cleared{
            recordOperation("getRecentCodeReset warmUpCycle callback value=$it", uploadAfter = true)
            callbackWarupCycle.invoke(it)
        }
        distance_since_codes_cleared{
            recordOperation("getRecentCodeReset distance callback value=$it", uploadAfter = true)
            callbackDistanceSinceCodeCleared.invoke(it)
        }
        time_since_trouble_codes_cleared {
            recordOperation("getRecentCodeReset timeSinceCleared callback value=$it", uploadAfter = true)
            callbackTimeSinceCodeCleared.invoke(it)
        }
        time_run_with_MIL_on{
            recordOperation("getRecentCodeReset milRunTime callback value=$it", uploadAfter = true)
            callbackTimeRunWithMilOn.invoke(it)
        }
        scope.launch {
            delay(1000)
            postOBDData { _,_->
                recordOperation("getRecentCodeReset postOBDData callback received", uploadAfter = true)
            }
        }

    }

    public fun warm_up_cycles_since_codes_cleared(callback: (String) -> Unit) {
        repairClubManager?.requestDataPoint("0130") {
            if (it.isNotEmpty()) {

                val scientificNotation = getScientificNotation(inputString = it)

                // Safely parse to Double or set to 0.0 if empty
                warmUpCyclesSinceCodesCleared = scientificNotation.toDoubleOrNull() ?: 0.0
                warmUpCyclesSinceCodesClearedstr = "-"
                warmUpCyclesSinceCodesClearedstr = warmUpCyclesSinceCodesCleared.toInt().toString()
                if(warmUpCyclesSinceCodesCleared == 0.0){
                    warmUpCyclesSinceCodesClearedstr = "-"
                }
                callback.invoke(warmUpCyclesSinceCodesClearedstr)
            }
        }
    }




    public fun distance_since_codes_cleared(callback: (String) -> Unit) {
        repairClubManager?.requestDataPoint("0131") { code ->
            if(code.isNullOrEmpty()){
                return@requestDataPoint
            }
            val notation = getScientificNotation(code)
            val distanceSinceCodesCleareddouble = (notation.toDoubleOrNull() ?: 0.0) / 1.609
            distanceSinceCodesCleared = distanceSinceCodesCleareddouble.toInt()
            distanceSinceCodesClearedstr = distanceSinceCodesCleared.toString()
            if(distanceSinceCodesCleared == 0){
                distanceSinceCodesClearedstr = "-"
            }
            callback.invoke(distanceSinceCodesClearedstr)
        }
    }


    public fun time_since_trouble_codes_cleared(callback: (String) -> Unit) {
        repairClubManager?.requestDataPoint("014E") {
            // if (!statusCodes.contains("time_since_trouble_codes_cleared")) {
            if(it.isNotEmpty()) {
                timeSinceTroubleCodesClearedstr = "-"
                val notation = getScientificNotation(it)
                val timeSinceTroubleCodesCleareddoble = (notation.toDoubleOrNull() ?: 0.0) / 60
                timeSinceTroubleCodesCleared = timeSinceTroubleCodesCleareddoble.toInt()
                timeSinceTroubleCodesClearedstr = timeSinceTroubleCodesCleared.toString()
                if(timeSinceTroubleCodesCleared == 0){
                    timeSinceTroubleCodesClearedstr = "-"
                }}
            callback.invoke(timeSinceTroubleCodesClearedstr)

        }


    }

    fun clearCode(){
        repairClubManager?.clearGenericCodes {

        }
    }

    public fun  clearCodesReset(){
        timeRunWithMILOn = 0
        timeRunWithMILOnstr = "-"
        timeSinceTroubleCodesCleared = 0
        timeSinceTroubleCodesClearedstr = "-"
        distanceSinceCodesCleared = 0
        distanceSinceCodesClearedstr = "-"
        warmUpCyclesSinceCodesCleared = 0.0
        warmUpCyclesSinceCodesClearedstr = "-"
    }

    public fun time_run_with_MIL_on(callback: (String) -> Unit) {

        repairClubManager?.requestDataPoint("014D") {
            if(it.isNotEmpty()) {
                timeRunWithMILOnstr = "-"
                val notation = getScientificNotation(it)
                val timeSinceTroubleCodesCleareddoble = (notation.toDoubleOrNull() ?: 0.0) / 60
                timeRunWithMILOn = timeSinceTroubleCodesCleareddoble.toInt()
                timeRunWithMILOnstr = timeRunWithMILOn.toString()
                if(timeRunWithMILOn == 0){
                    timeRunWithMILOnstr = "-"
                }}
            callback.invoke(timeRunWithMILOnstr)
        }

    }

    fun getScientificNotation(inputString: String): String {
        var notation = ""

        // Check if inputString is empty before conversion
        if (inputString.isNotBlank()) {
            // Attempt to convert the input string to a Double
            try {
                val sciNotationValue = inputString.toDoubleOrNull()

                if (sciNotationValue != null) {
                    println("Scientific Notation Value: $sciNotationValue")
                    notation = sciNotationValue.roundToInt().toString()
                }
            }catch (ex:Exception){

            }

        }
        return notation
    }




    public fun isManualResetSuspected(): Int {
        return if(warmUpCyclesSinceCodesClearedstr == "-" || distanceSinceCodesClearedstr == "-"){
            -1
        }else if (distanceSinceCodesCleared >= 100 && warmUpCyclesSinceCodesCleared > 25){
            1
        }else{
            0
        }
    }

    public fun getRepairCostSummary(vinNumber:String,dtcErrorCodeArray:List<DTCResponseModel>,callback: (Boolean,JSONObject?) -> Unit) {
        if(dtcErrorCodeArray.isEmpty()){
            callback.invoke(false,null)
            return
        }
        processDtcCodes(vinNumber,dtcErrorCodeArray) { status, json ->
            callback.invoke(status,json)
        }
    }

    private fun mapToJson(value: Any?): Any? =
        when (value) {
            is Map<*, *> -> {
                val obj = JSONObject()
                value.forEach { (k, v) ->
                    if (k is String) obj.put(k, mapToJson(v))
                }
                obj
            }
            is List<*> -> JSONArray(value.map { mapToJson(it) })
            else -> value
        }
    fun processDtcCodes(
        vinNumber: String,
        dtcErrorCodeArray: List<DTCResponseModel>,
        callback: (Boolean, JSONObject?) -> Unit
    ) {
        recordOperation(
            "processDtcCodes started vinPresent=${vinNumber.isNotBlank()} moduleCount=${dtcErrorCodeArray.size}",
            vinOverride = vinNumber
        )
        val dtcArr = mutableListOf<Map<String, String>>()

        dtcErrorCodeArray.forEach { model ->
            val module = model.moduleName

            model.dtcCodeArray.forEach { dtc ->
                val status = dtc.status.lowercase()

                if (
                    status.contains("active") ||
                    status.contains("confirmed") ||
                    status.contains("permanent")
                ) {
                    val cleanedDesc = dtc.desc
                        ?.replace(Regex("[^a-zA-Z0-9 .,]"), "")
                        ?.replace(Regex("\\s+"), " ")
                        ?.trim()
                        ?: ""

                    dtcArr.add(
                        mapOf(
                            "code" to dtc.dtcErrorCode,
                            "module" to module,
                            "code_desc" to cleanedDesc
                        )
                    )
                }
            }
        }

        if (scanID.isEmpty() || dtcArr.isEmpty()) {
            recordOperation(
                "processDtcCodes completed success=false reason=${if (scanID.isEmpty()) "missing_scan_id" else "no_active_codes"}",
                uploadAfter = true,
                vinOverride = vinNumber
            )
            callback(false, null)
            return
        }

        val chunks = dtcArr.chunked(5)
        var success = 0
        var failure = 0
        var lastSuccessResponse: JSONObject? = null

        chunks.forEach { chunk ->
            val params = mapOf(
                "dtcCode" to chunk,
                "vin" to vinNumber
            )

            callApiJSON(
                getBaseURL(isProductionReady) + variables?.repairInfo,
                params
            ) { status, json ->
                recordOperation(
                    "processDtcCodes chunk callback success=$status chunkSize=${chunk.size}",
                    uploadAfter = true,
                    vinOverride = vinNumber
                )
                CoroutineScope(Dispatchers.Main).launch {

                    if (status) {
                        success++
                        if (json != null) lastSuccessResponse = json
                    } else {
                        failure++
                    }

                    if (success + failure == chunks.size) {
                        if (success == 0) {
                            recordOperation("processDtcCodes completed success=false allChunksFailed=$failure", uploadAfter = true, vinOverride = vinNumber)
                            callback(false, null)
                            return@launch
                        }

                        postRepairCost(dtcErrorCodeArray, lastSuccessResponse)
                        recordOperation(
                            "processDtcCodes completed success=true successfulChunks=$success failedChunks=$failure",
                            uploadAfter = true,
                            vinOverride = vinNumber
                        )
                        callback(true, lastSuccessResponse)
                    }
                }
            }
        }
    }
    private inline fun logDebug(message: () -> String) {
        if (!isProductionReady) {
            Log.d("API_LOG", message())
        }
    }
    private val httpClient: OkHttpClient by lazy {
        val logging = HttpLoggingInterceptor { message ->
            logDebug { message }
        }.apply {
            level = HttpLoggingInterceptor.Level.HEADERS
        }

        OkHttpClient.Builder()
            .connectTimeout(130, TimeUnit.SECONDS)
            .writeTimeout(130, TimeUnit.SECONDS)
            .readTimeout(130, TimeUnit.SECONDS)
            .callTimeout(145, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .addInterceptor(logging)
            .build()
    }
    private fun callApiJSON(
        url: String,
        params: Map<String, Any>,
        callback: (Boolean, JSONObject?) -> Unit
    ) {
        val jsonBody = mapToJson(params) as JSONObject

        val requestBody = jsonBody
            .toString()
            .toRequestBody("application/json; charset=utf-8".toMediaType())

        val request = Request.Builder()
            .url(url)
            .post(requestBody)
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "application/json")
            .addHeader("access-token", variables?.access_token.orEmpty())
            .addHeader("server-key", variables?.server_key.orEmpty())
            .build()

        httpClient.newCall(request).enqueue(object : Callback {

            override fun onFailure(call: Call, e: IOException) {
                Log.e("API_LOG", "API Failure", e)
                callback(false, null)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val bodyString = it.body?.string()
                    logDebug { "Response body = $bodyString" }
                    val jsonObject = try {
                        bodyString?.let { JSONObject(it) }
                    } catch (e: Exception) {
                        null
                    }

                    callback(it.isSuccessful, jsonObject)
                }
            }
        })
    }

    private fun postRepairCost(dtcErrorCodeArray: List<DTCResponseModel>, jsonObject: JSONObject?) {
        // Implement the API call for repair cost
        if(!scanID.isEmpty() && !dtcErrorCodeArray.isEmpty()){
            val response = makeJsonOfResponse(jsonObject)
            callApiJSON(getBaseURL(isProductionReady) + variables?.repairCost,response){ status, response ->

            }

        }

    }
    private fun makeJsonOfResponse(jsonObject: JSONObject?): Map<String, Any> {
        return mapOf(
            "scan_id" to scanID,
            "repaircost" to jsonObject.toString(),
        )
    }

    fun postOBDData(callback: (Boolean, String?) -> Unit) {

        val url = getBaseURL(isProductionReady) + variables?.scanUpdate
        if(scanID.isNullOrEmpty()){
            return
        }
        // -----------------------------
        // Build emission readiness array
        // -----------------------------
        val readinessArray = JSONArray()
        emissionList.forEach { readiness ->
            val item = JSONObject().apply {
                put("description", readiness.description)
                put("available", readiness.available)
                put("complete", readiness.complete)
                put("name", readiness.name)
                put("finalstatus", checkPassFailEmission())
            }
            readinessArray.put(item)
        }

        // -----------------------------
        // Build code_reset object
        // -----------------------------
        val codeReset = JSONObject().apply {
            put("warm_up_cycles_since_codes_cleared", warmUpCyclesSinceCodesClearedstr)
            put("distance_since_codes_cleared", distanceSinceCodesClearedstr)
            put("time_since_trouble_codes_cleared", timeSinceTroubleCodesClearedstr)
            put("time_run_with_MIL_on", timeRunWithMILOnstr)
            put("suspicion_level", isManualResetSuspected())

            when (isManualResetSuspected()) {
                0 -> put("suspicion_passfail", "FAIL")
                1 -> put("suspicion_passfail", "PASS")
                else -> put("suspicion_passfail", "N/A")
            }
        }

        // -----------------------------
        // Build recall history array
        // -----------------------------
        val recallHistory = JSONArray()

        recallResponse?.results?.forEach { recall ->
            val item = JSONObject()

                item.put("NHTSACampaignNumber", recall.nhtsaCampaignNumber ?: "N/A")
                item.put("NHTSAActionNumber", recall.mfgCampaignNumber ?: "N/A")
                item.put("ReportReceivedDate", recall.nhtsaRecallDate ?: "N/A")
                item.put("Component", recall.componentDescription ?: "N/A")
                item.put("Remedy", recall.correctiveSummary ?: "N/A")
                item.put("Notes", recall.recallNotes ?: "N/A")
                item.put(
                    "StopSale",
                    if (recall.stopSale?.uppercase() == "YES") "YES" else "-"
                )
                item.put(
                    "Summary",
                    recall.subject ?: recall.defectSummary ?: "N/A"
                )
                item.put("Consequence", recall.consequenceSummary ?: "N/A")


            recallHistory.put(item)
        }

        // -----------------------------
        // Final request body
        // -----------------------------
        val bodyJson = JSONObject().apply {
            put("scan_id", scanID)
            put("code_reset", codeReset)
            put("emmission", readinessArray)
            put("recall_history", recallHistory)
        }

        val requestBody = bodyJson
            .toString()
            .toRequestBody("application/json".toMediaType())

        // -----------------------------
        // OkHttp request
        // -----------------------------
        val request = Request.Builder()
            .url(url)
            .post(requestBody)
            .addHeader("Content-Type", "application/json")
            .addHeader("access-token", variables?.access_token ?: "")
            .addHeader("server-key", variables?.server_key ?: "")
            .build()

        OkHttpClient().newCall(request).enqueue(object : Callback {

            override fun onFailure(call: Call, e: IOException) {
                callback(false, e.message)
            }

            override fun onResponse(call: Call, response: Response) {
                val responseText = response.body?.string()
                callback(true, responseText)
            }
        })
    }



}
public  data class  EmissionRediness (
    var name:String = "",
    var available:Boolean = false,
    var complete:Boolean = false,
    var description:String = ""

)
