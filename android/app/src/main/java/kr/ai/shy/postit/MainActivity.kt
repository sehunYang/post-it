package kr.ai.shy.postit

import android.appwidget.AppWidgetManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.ValueEventListener
import com.google.firebase.storage.StorageException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kr.ai.shy.postit.databinding.ActivityMainBinding
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: NoteAdapter

    private var notes: List<Note> = emptyList()
    private var pinnedId: String? = null
    private var editingId: String? = null

    /** 다중 선택 모드. 비어 있지 않은 동안만 켜집니다. */
    private var selectionMode = false
    private val selectedIds = linkedSetOf<String>()

    private var listener: ValueEventListener? = null
    private var listeningUid: String? = null

    private val authListener = FirebaseAuth.AuthStateListener { onAuthChanged() }

    /** "사진·파일 첨부" — 시스템 파일 선택기에서 여러 개를 고릅니다. */
    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) uploadFiles(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (!firebaseReady()) return

        setUpList()
        setUpComposer()
        setUpSelection()
        setUpAddWidget()
        setUpUpdateBanner()

        binding.btnSignin.setOnClickListener { signIn() }
        binding.btnSignout.setOnClickListener { signOut() }

        Repo.auth.addAuthStateListener(authListener)

        // 선택 모드에서는 뒤로가기가 앱을 닫지 않고 모드만 빠져나갑니다.
        // (targetSdk 35+ 의 예측형 뒤로가기에서는 onBackPressed() 가 호출되지 않으므로 디스패처를 씁니다.)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = exitSelection()
        }.also { backCallback = it })
    }

    private var backCallback: OnBackPressedCallback? = null

    override fun onDestroy() {
        if (firebaseAvailable) {
            Repo.auth.removeAuthStateListener(authListener)
            detachListener()
        }
        super.onDestroy()
    }

    /* ---------- Firebase 준비 확인 ---------- */

    private var firebaseAvailable = false

    private fun firebaseReady(): Boolean {
        firebaseAvailable = runCatching { Repo.auth; true }.getOrDefault(false)
        if (!firebaseAvailable) {
            AlertDialog.Builder(this)
                .setTitle("Firebase 설정이 없습니다")
                .setMessage(
                    "app/google-services.json 파일이 없거나 잘못되었습니다.\n\n" +
                        "Firebase 콘솔에서 이 앱(kr.ai.shy.postit)을 등록하고 " +
                        "google-services.json 을 android/app/ 아래에 넣은 뒤 다시 빌드해 주세요."
                )
                .setCancelable(false)
                .setPositiveButton("닫기") { _, _ -> finish() }
                .show()
        }
        return firebaseAvailable
    }

    /* ---------- 로그인 ---------- */

    /** google-services.json 이 만들어 준 값을 먼저 쓰고, 없으면 수동 설정값을 씁니다. */
    private fun webClientId(): String {
        val resId = resources.getIdentifier("default_web_client_id", "string", packageName)
        val generated = if (resId != 0) getString(resId) else ""
        return generated.ifEmpty { getString(R.string.web_client_id) }
    }

    private fun signIn() {
        val clientId = webClientId()
        if (clientId.isEmpty()) {
            Toast.makeText(this, "웹 클라이언트 ID 를 찾을 수 없습니다.", Toast.LENGTH_LONG).show()
            return
        }

        binding.btnSignin.isEnabled = false
        lifecycleScope.launch {
            try {
                val option = GetGoogleIdOption.Builder()
                    .setFilterByAuthorizedAccounts(false)
                    .setServerClientId(clientId)
                    .setAutoSelectEnabled(false)
                    .build()

                val request = GetCredentialRequest.Builder()
                    .addCredentialOption(option)
                    .build()

                val response = CredentialManager.create(this@MainActivity)
                    .getCredential(this@MainActivity, request)

                val credential = response.credential
                if (credential is CustomCredential &&
                    credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
                ) {
                    val idToken = GoogleIdTokenCredential.createFrom(credential.data).idToken
                    Repo.auth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null)).await()
                } else {
                    Toast.makeText(this@MainActivity, R.string.signin_failed, Toast.LENGTH_SHORT).show()
                }
            } catch (t: Throwable) {
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.signin_failed) + "\n" + (t.localizedMessage ?: ""),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                binding.btnSignin.isEnabled = true
            }
        }
    }

    private fun signOut() {
        detachListener()
        Repo.auth.signOut()
        Repo.clearCache(this)
        PostItWidget.renderAll(this)
    }

    private fun onAuthChanged() {
        val uid = Repo.uid()
        if (uid == null) {
            detachListener()
            notes = emptyList()
            pinnedId = null
            binding.gate.visibility = View.VISIBLE
            binding.app.visibility = View.GONE
            return
        }

        binding.gate.visibility = View.GONE
        binding.app.visibility = View.VISIBLE
        binding.accountMail.text = Repo.auth.currentUser?.email.orEmpty()
        attachListener(uid)
        checkUpdate()
    }

    /* ---------- 위젯 추가 ---------- */

    private fun setUpAddWidget() {
        // 런처가 "바로 추가" 를 지원하지 않으면 버튼을 아예 숨깁니다.
        val manager = AppWidgetManager.getInstance(this)
        val supported = runCatching { manager.isRequestPinAppWidgetSupported }.getOrDefault(false)
        binding.btnAddWidget.visibility = if (supported) View.VISIBLE else View.GONE
        binding.btnAddWidget.setOnClickListener { askWidgetSize() }
    }

    private fun askWidgetSize() {
        val labels = arrayOf(getString(R.string.add_widget_wide), getString(R.string.add_widget_square))
        AlertDialog.Builder(this)
            .setTitle(R.string.add_widget)
            .setItems(labels) { _, which ->
                val provider =
                    if (which == 0) PostItWidget::class.java else PostItWidgetSmall::class.java
                pinWidget(provider)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pinWidget(provider: Class<*>) {
        val manager = AppWidgetManager.getInstance(this)
        val ok = runCatching {
            manager.requestPinAppWidget(ComponentName(this, provider), null, null)
        }.getOrDefault(false)
        if (!ok) Toast.makeText(this, R.string.add_widget_failed, Toast.LENGTH_LONG).show()
    }

    /* ---------- 새 버전 알림 ---------- */

    private var updateChecked = false

    private fun setUpUpdateBanner() {
        binding.btnUpdate.setOnClickListener { latestVersion?.let(::startUpdate) }
    }

    private var latestVersion: String? = null
    private var updating = false

    /**
     * 화면이 살아 있는 동안 한 번만 확인합니다. 실패하면 배너를 그냥 숨겨 둡니다.
     * 새 버전이 있으면 배너를 띄우고, 그 버전을 처음 본 것이면 바로 받아서 설치 화면까지 갑니다.
     * (설치를 취소했다면 다음부터는 배너의 "업데이트" 를 눌러야 진행합니다.)
     */
    private fun checkUpdate() {
        if (updateChecked) return
        updateChecked = true
        lifecycleScope.launch {
            val latest = runCatching { Update.newerVersion(applicationContext) }.getOrNull()
            if (latest == null) {
                binding.updateBanner.visibility = View.GONE
                return@launch
            }
            latestVersion = latest
            binding.updateText.text = getString(R.string.update_available, latest)
            binding.updateBanner.visibility = View.VISIBLE

            val prefs = getSharedPreferences("postit.update", Context.MODE_PRIVATE)
            if (prefs.getString("offered", null) != latest) {
                prefs.edit().putString("offered", latest).apply()
                startUpdate(latest)
            }
        }
    }

    /** 새 APK 를 받아 시스템 설치 화면으로 넘깁니다. 받는 동안 배너에 진행 상황을 보여 줍니다. */
    private fun startUpdate(version: String) {
        if (updating) return
        updating = true
        binding.btnUpdate.isEnabled = false
        lifecycleScope.launch {
            try {
                val apk = Update.download(applicationContext) { percent ->
                    runOnUiThread {
                        binding.updateText.text = getString(R.string.update_downloading, version, percent.coerceAtLeast(0))
                    }
                }
                binding.updateText.text = getString(R.string.update_installing, version)
                Update.install(applicationContext, apk)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.w(NoteFiles.TAG, "update failed", t)
                Toast.makeText(this@MainActivity, R.string.update_failed, Toast.LENGTH_LONG).show()
            } finally {
                updating = false
                binding.btnUpdate.isEnabled = true
                // 설치가 끝나면 앱이 새 버전으로 다시 뜹니다. 취소했거나 실패했으면 배너가 그대로 남습니다.
                binding.updateText.text = getString(R.string.update_available, version)
            }
        }
    }

    /* ---------- 실시간 목록 ---------- */

    private fun attachListener(uid: String) {
        if (listeningUid == uid && listener != null) return
        detachListener()

        val l = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                pinnedId = snapshot.child("pinned").getValue(String::class.java)
                notes = snapshot.child("notes").children.mapNotNull(Repo::parseNote)
                    .sortedByDescending { if (it.updatedAt > 0) it.updatedAt else it.createdAt }

                render()
                syncWidget()
            }

            override fun onCancelled(error: DatabaseError) {
                Toast.makeText(
                    this@MainActivity,
                    "읽기 실패: " + error.message,
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        Repo.rootRef(uid).addValueEventListener(l)
        listener = l
        listeningUid = uid
    }

    private fun detachListener() {
        val uid = listeningUid
        val l = listener
        if (uid != null && l != null) Repo.rootRef(uid).removeEventListener(l)
        listener = null
        listeningUid = null
    }

    private fun syncWidget() {
        lifecycleScope.launch {
            val state = Repo.syncWidgetState(applicationContext)
            PostItWidget.renderAll(applicationContext)
            // 고정된 글이 사진·파일이면 미리 받아 둡니다(위젯을 눌렀을 때 바로 복사되게).
            NoteFiles.prefetch(applicationContext, state)
        }
    }

    /* ---------- 화면 그리기 ---------- */

    private fun setUpList() {
        adapter = NoteAdapter(
            onCopy = ::copyToClipboard,
            onPin = { note, pinned -> togglePin(note, pinned) },
            onMore = ::showMore,
            onLongPress = ::enterSelection,
            onToggleSelect = ::toggleSelect
        )
        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = adapter
    }

    /** 지금 목록 맨 위에 있는 글. 바뀌면(새 글·새로 고정) 맨 위로 올려 보여 줍니다. */
    private var topId: String? = null

    private fun render() {
        // 선택해 둔 글이 다른 기기에서 지워졌을 수 있으므로 실제 목록과 맞춥니다.
        if (selectionMode) {
            selectedIds.retainAll(notes.map { it.id }.toSet())
            if (selectedIds.isEmpty()) exitSelection() else updateSelectionBar()
        }

        val rows = notes
            .map { NoteRow(it, it.id == pinnedId, selectionMode, it.id in selectedIds) }
            .sortedByDescending { it.pinned }
        // 새 글은 맨 위에 끼어드는데, 목록은 보던 자리를 지키므로 그냥 두면 새 글이 화면 위로 숨습니다.
        val top = rows.firstOrNull()?.note?.id
        val topChanged = top != null && top != topId
        topId = top
        adapter.submitList(rows) { if (topChanged) binding.list.scrollToPosition(0) }
        binding.empty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    /* ---------- 다중 선택 ---------- */

    private fun setUpSelection() {
        binding.btnExitSelection.setOnClickListener { exitSelection() }
        binding.btnDeleteSelected.setOnClickListener { confirmDeleteSelected() }
        binding.btnSelectAll.setOnClickListener {
            if (selectedIds.size == notes.size) {
                // 전부 선택된 상태에서 다시 누르면 하나만 남기지 않고 모드를 빠져나갑니다.
                exitSelection()
            } else {
                selectedIds.clear()
                selectedIds.addAll(notes.map { it.id })
                render()
            }
        }
    }

    private fun enterSelection(note: Note) {
        if (selectionMode) return
        selectionMode = true
        selectedIds.clear()
        selectedIds.add(note.id)
        cancelEdit()
        binding.composer.visibility = View.GONE
        binding.selectionBar.visibility = View.VISIBLE
        backCallback?.isEnabled = true
        render()
    }

    private fun exitSelection() {
        selectionMode = false
        selectedIds.clear()
        binding.selectionBar.visibility = View.GONE
        binding.composer.visibility = View.VISIBLE
        backCallback?.isEnabled = false
        render()
    }

    private fun toggleSelect(note: Note) {
        if (!selectedIds.remove(note.id)) selectedIds.add(note.id)
        if (selectedIds.isEmpty()) exitSelection() else render()
    }

    private fun updateSelectionBar() {
        binding.selectionCount.text = getString(R.string.selection_count, selectedIds.size)
        binding.btnSelectAll.setText(
            if (selectedIds.size == notes.size) R.string.deselect_all else R.string.select_all
        )
    }

    private fun confirmDeleteSelected() {
        val uid = Repo.uid() ?: return
        val ids = selectedIds.toList()
        if (ids.isEmpty()) return
        val targets = notes.filter { it.id in selectedIds }

        AlertDialog.Builder(this)
            .setTitle(getString(R.string.delete_many_title, ids.size))
            .setMessage(R.string.delete_many_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.action_delete) { _, _ ->
                binding.btnDeleteSelected.isEnabled = false
                lifecycleScope.launch {
                    runCatching { Repo.deleteNotes(applicationContext, uid, targets) }
                        .onSuccess {
                            exitSelection()
                            Toast.makeText(
                                this@MainActivity,
                                getString(R.string.deleted_many, ids.size),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        .onFailure {
                            Toast.makeText(
                                this@MainActivity,
                                it.localizedMessage ?: "삭제에 실패했습니다.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    binding.btnDeleteSelected.isEnabled = true
                }
            }
            .show()
    }

    /* ---------- 입력 ---------- */

    private fun setUpComposer() {
        updateCounter()
        binding.input.doAfterTextChanged { updateCounter() }
        binding.btnSave.setOnClickListener { save() }
        binding.btnCancelEdit.setOnClickListener { cancelEdit() }
        binding.btnAttach.setOnClickListener { pickFiles.launch(arrayOf("*/*")) }
        binding.checkOriginal.isChecked = NoteFiles.keepOriginal(this)
        binding.checkOriginal.setOnCheckedChangeListener { _, checked -> NoteFiles.setKeepOriginal(this, checked) }
    }

    /** 고른 파일들을 하나의 파일 글로 올립니다. 올리는 동안 버튼에 진행 상황을 보여 줍니다. */
    private fun uploadFiles(uris: List<Uri>) {
        val uid = Repo.uid() ?: return
        binding.btnAttach.isEnabled = false
        binding.btnAttach.setText(R.string.uploading)
        lifecycleScope.launch {
            try {
                Repo.addFileNote(applicationContext, uid, uris) { p ->
                    binding.btnAttach.text =
                        if (p.totalFiles > 1) getString(R.string.uploading_progress, p.doneFiles, p.totalFiles, p.percent)
                        else getString(R.string.uploading_percent, p.percent)
                }
                toast(R.string.saved)
            } catch (t: Throwable) {
                val message = if (t is StorageException && t.errorCode == StorageException.ERROR_NOT_AUTHORIZED) {
                    getString(R.string.files_denied)
                } else {
                    t.localizedMessage ?: "저장에 실패했습니다."
                }
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            } finally {
                binding.btnAttach.isEnabled = true
                binding.btnAttach.setText(R.string.attach)
            }
        }
    }

    private fun updateCounter() {
        binding.counter.text = getString(R.string.char_count, binding.input.text?.length ?: 0)
    }

    private fun save() {
        val uid = Repo.uid() ?: return
        val text = binding.input.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, R.string.empty_input, Toast.LENGTH_SHORT).show()
            return
        }

        val id = editingId
        binding.btnSave.isEnabled = false
        lifecycleScope.launch {
            try {
                if (id != null) {
                    Repo.updateNote(uid, id, text)
                    toast(R.string.updated)
                    cancelEdit()
                } else {
                    Repo.addNote(uid, text)
                    binding.input.setText("")
                    toast(R.string.saved)
                }
            } catch (t: Throwable) {
                Toast.makeText(this@MainActivity, friendly(t), Toast.LENGTH_LONG).show()
            } finally {
                binding.btnSave.isEnabled = true
            }
        }
    }

    private fun startEdit(note: Note) {
        editingId = note.id
        binding.input.setText(note.text)
        binding.input.setSelection(note.text.length)
        binding.input.requestFocus()
        binding.btnSave.setText(R.string.save_edit)
        binding.btnCancelEdit.visibility = View.VISIBLE
    }

    private fun cancelEdit() {
        editingId = null
        binding.input.setText("")
        binding.btnSave.setText(R.string.save)
        binding.btnCancelEdit.visibility = View.GONE
    }

    /* ---------- 항목 동작 ---------- */

    private fun copyToClipboard(note: Note) {
        if (note.isFileNote) {
            withLocalFiles(note) { locals ->
                val clip = NoteFiles.copyClip(applicationContext, getString(R.string.app_name), note.files, locals)
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(clip)
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) toast(R.string.copied)
            }
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), note.text))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) toast(R.string.copied)
    }

    /** 파일 글을 다른 앱으로 보냅니다(하나면 SEND, 여럿이면 SEND_MULTIPLE). */
    private fun shareFiles(note: Note) {
        withFiles(note) { uris ->
            val send = NoteFiles.shareIntent(this, getString(R.string.app_name), note.files, uris)
            runCatching { startActivity(Intent.createChooser(send, getString(R.string.share_files_title))) }
        }
    }

    /**
     * 파일 글의 파일들을 기기에 받아 두고(이미 있으면 그대로) content:// 주소로 [block] 을 부릅니다.
     * 오래 걸리면 화면 아래에 진행 상황을 띄우고, 받지 못하면 전에 받아 둔 파일이라도 씁니다.
     */
    private fun withFiles(note: Note, block: (List<Uri>) -> Unit) =
        withLocalFiles(note) { block(NoteFiles.contentUris(applicationContext, it)) }

    /** [withFiles] 와 같되, 받아 둔 파일 자체를 [block] 에 넘깁니다. */
    private fun withLocalFiles(note: Note, block: suspend (List<File>) -> Unit) {
        lifecycleScope.launch {
            var percent = 0
            val slow = launch {
                delay(400)
                binding.status.text = getString(R.string.downloading_percent, percent)
                binding.status.visibility = View.VISIBLE
            }
            val locals = try {
                runCatching {
                    NoteFiles.download(applicationContext, note.id, note.files) {
                        percent = it
                        if (binding.status.visibility == View.VISIBLE) {
                            binding.status.text = getString(R.string.downloading_percent, it)
                        }
                    }
                }.getOrNull() ?: NoteFiles.cached(applicationContext, note.id, note.files)
            } finally {
                slow.cancel()
                binding.status.visibility = View.GONE
            }
            if (locals == null) {
                Toast.makeText(this@MainActivity, R.string.files_download_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            block(locals)
        }
    }

    private fun togglePin(note: Note, pinned: Boolean) {
        val uid = Repo.uid() ?: return
        lifecycleScope.launch {
            runCatching { Repo.setPinned(uid, if (pinned) null else note.id) }
                .onSuccess { toast(if (pinned) R.string.unpinned_done else R.string.pinned_done) }
                .onFailure {
                    Toast.makeText(this@MainActivity, friendly(it), Toast.LENGTH_LONG).show()
                }
        }
    }

    private fun showMore(anchor: View, note: Note) {
        PopupMenu(this, anchor).apply {
            // 파일 글은 고쳐 쓰지 않습니다(docs/FILES.md). 대신 다른 앱으로 보내는 "공유" 를 둡니다.
            if (note.isFileNote) menu.add(0, 3, 0, R.string.action_share)
            else menu.add(0, 1, 0, R.string.action_edit)
            menu.add(0, 2, 1, R.string.action_delete)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> { startEdit(note); true }
                    2 -> { confirmDelete(note); true }
                    3 -> { shareFiles(note); true }
                    else -> false
                }
            }
            show()
        }
    }

    private fun confirmDelete(note: Note) {
        val preview = if (note.text.length > 24) note.text.take(24) + "…" else note.text
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_confirm_title)
            .setMessage("\"" + preview + "\"")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.action_delete) { _, _ ->
                val uid = Repo.uid() ?: return@setPositiveButton
                lifecycleScope.launch {
                    runCatching { Repo.deleteNote(applicationContext, uid, note) }
                        .onSuccess {
                            if (editingId == note.id) cancelEdit()
                            toast(R.string.deleted)
                        }
                        .onFailure {
                            Toast.makeText(this@MainActivity, friendly(it), Toast.LENGTH_LONG).show()
                        }
                }
            }
            .show()
    }

    private fun toast(resId: Int) = Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()

    /**
     * 실패 이유를 사람이 읽을 수 있는 말로 바꿉니다.
     * 데이터베이스 규칙이 글 길이를 막으면 권한 오류로 돌아오는데,
     * 그대로 보여 주면 무슨 일인지 알 수 없어서 길이 제한으로 안내합니다.
     */
    private fun friendly(t: Throwable): String {
        val message = t.message.orEmpty()
        val denied = message.contains("Permission denied", ignoreCase = true) ||
            message.contains("PERMISSION_DENIED", ignoreCase = true)
        return if (denied) "글 하나는 5,000자까지 저장할 수 있습니다."
        else t.localizedMessage ?: "실패했습니다."
    }
}
