package com.hpu.musicplayer.ui.fragment

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.widget.EditText
import android.widget.ImageView
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.hpu.musicplayer.R
import com.hpu.musicplayer.data.AppDatabase
import com.hpu.musicplayer.data.Song
import com.hpu.musicplayer.databinding.FragmentSongsBinding
import com.hpu.musicplayer.service.MusicService
import com.hpu.musicplayer.ui.adapter.SongAdapter
import com.hpu.musicplayer.utils.AudioTranscoder
import com.hpu.musicplayer.utils.CoverMigration
import com.hpu.musicplayer.utils.SettingsPreferences
import com.hpu.musicplayer.viewmodel.PlayerViewModel
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

class SongsFragment : Fragment() {

    private var _binding: FragmentSongsBinding? = null
    private val binding get() = _binding!!
    private lateinit var playerViewModel: PlayerViewModel

    private var allSongs = emptyList<Song>()
    private lateinit var adapter: SongAdapter

    private var currentQuery = ""

    private var hasAutoScrolledToCurrent = false

    private var ignoreNextPlaylistUpdate = false

    // 文件夹选择器
    private val selectFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            requireActivity().contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            val bundle = Bundle().apply {
                putStringArrayList("folderUris", arrayListOf(uri.toString()))
            }
            findNavController().navigate(
                R.id.scanResultFragment, bundle,
                androidx.navigation.NavOptions.Builder()
                    .setEnterAnim(R.anim.slide_in_right)
                    .setExitAnim(R.anim.slide_out_left)
                    .setPopEnterAnim(R.anim.slide_in_left)
                    .setPopExitAnim(R.anim.slide_out_right)
                    .build()
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setHasOptionsMenu(true)
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        inflater.inflate(R.menu.menu_main, menu)
        super.onCreateOptionsMenu(menu, inflater)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_scan_all -> {
                val bundle = Bundle().apply { putBoolean("scanAll", true) }
                findNavController().navigate(
                    R.id.scanResultFragment, bundle,
                    androidx.navigation.NavOptions.Builder()
                        .setEnterAnim(R.anim.slide_in_right)
                        .setExitAnim(R.anim.slide_out_left)
                        .setPopEnterAnim(R.anim.slide_in_left)
                        .setPopExitAnim(R.anim.slide_out_right)
                        .build()
                )
                return true
            }
            R.id.action_scan_custom -> {
                selectFolderLauncher.launch(null)
                return true
            }
        }
        return super.onOptionsItemSelected(item)
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSongsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        playerViewModel = ViewModelProvider(requireActivity())[PlayerViewModel::class.java]

        // 1. 先创建 adapter
        adapter = SongAdapter(
            onItemClick = { song ->
                playerViewModel.playOrResume(song)
                val action = SongsFragmentDirections.actionSongsFragmentToPlayerFragment(song.id)
                findNavController().navigate(action)
            },
            onDeleteClick = { song -> deleteSong(song) },
            onInfoClick = { song -> showSongInfo(song) },
            onFavoriteClick = { song -> toggleFavorite(song) },
            onAddToQueueClick = { song -> addToQueue(song) }
        )

        binding.recyclerViewSongs.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerViewSongs.adapter = adapter

        // 2. 通过 ViewModel 监听数据库歌曲列表（避免直接依赖 DAO）
        viewLifecycleOwner.lifecycleScope.launch {
            playerViewModel.allSongs.collect { songs ->
                allSongs = songs
                // 展示列表：无搜索时直接使用歌曲库顺序，有搜索时按过滤结果
                val displayList = if (currentQuery.isEmpty()) {
                    songs
                } else {
                    songs.filter {
                        it.title.contains(currentQuery, true) ||
                                it.artist.contains(currentQuery, true) ||
                                it.album.contains(currentQuery, true)
                    }
                }
                // ID 列表与上次完全相同则跳过 submitList，避免切换页面返回时列表刷新
                val newIds = displayList.map { it.id }
                if (newIds != playerViewModel.lastDisplaySongIds) {
                    adapter.submitList(displayList)
                    playerViewModel.lastDisplaySongIds = newIds
                }

                // 冷启动定位到当前播放歌曲（需列表已就绪）
                maybeScrollToCurrentSong()

                // 空态提示在任何路径（含 isRestoringState 早退前）都要更新
                binding.emptyView.visibility = if (displayList.isEmpty()) View.VISIBLE else View.GONE

                if (ignoreNextPlaylistUpdate) {
                    ignoreNextPlaylistUpdate = false
                    // 已经通过 removeSongByIndex 更新了 Service，这里跳过 setPlaylist
                    Log.d("SongsFragment", "Ignoring playlist update after manual deletion")
                } else {
                    // 正常更新（增、改等）
                    // 冷启动恢复期间跳过 setPlaylist，避免覆盖 restoreSong 的状态
                    if (MusicService.isRestoringState) return@collect
                    // 搜索过滤是纯显示行为：过滤子集不能作为播放列表，
                    // 否则正在播放的歌曲若不匹配搜索词会被立即停止；仅无搜索时同步完整列表
                    if (currentQuery.isEmpty()) {
                        // 播放列表也按展示顺序设置
                        // 用 ID 列表比较，避免引用不同但内容相同时重复设置
                        val currentServiceIds = MusicService.playlistFlow.value.map { it.id }
                        val newPlaylistIds = displayList.map { it.id }
                        if (newPlaylistIds != currentServiceIds) {
                            playerViewModel.setPlaylist(displayList)
                        }
                    }
                }
            }
        }

        // 3. 监听当前播放歌曲变化，更新列表高亮（此时 adapter 已初始化）
        viewLifecycleOwner.lifecycleScope.launch {
            playerViewModel.playerState.collect { data ->
                val songId = data.currentSong?.id ?: -1
                adapter.updateCurrentSongId(songId)
                // 冷启动恢复的 currentSong 可能晚于列表加载，这里补一次定位
                maybeScrollToCurrentSong()
            }
        }

        setupSearchView()
    }

    private fun setupSearchView() {
        val searchEditText = binding.root.findViewById<EditText>(R.id.searchEditText)
        val clearButton = binding.root.findViewById<ImageView>(R.id.ivClear)

        // 设置初始hint文本
        searchEditText.hint = "搜索本地音乐"

        // 搜索框焦点变化监听
        searchEditText.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                // 获得焦点时，如果内容为空，显示详细hint
                if (searchEditText.text.isEmpty()) {
                    searchEditText.hint = "搜索本地歌曲、歌手"
                }
                // 有焦点时就显示清除按钮（即使内容为空）
                clearButton.visibility = View.VISIBLE
            } else {
                // 失去焦点时，显示默认hint
                searchEditText.hint = "搜索本地音乐"
                // 失去焦点时隐藏清除按钮
                clearButton.visibility = View.GONE
            }
        }

        searchEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString()?.trim() ?: ""
                currentQuery = query   // 记录当前查询
                // 根据是否有焦点来设置不同的hint文本
                if (searchEditText.hasFocus()) {
                    if (query.isEmpty()) {
                        searchEditText.hint = "搜索本地歌曲、歌手"
                    } else {
                        // 有内容时清空hint，避免与文字重叠
                        searchEditText.hint = ""
                    }
                }

                // 控制清除按钮的显示/隐藏：焦点由监听管理，此处不再处理
                // 保持原有逻辑即可，因为焦点监听已经处理了可见性

                val filtered = if (query.isEmpty()) {
                    // 搜索清空时，回到完整的歌曲库顺序
                    allSongs
                } else allSongs.filter { song ->
                    song.title.contains(query, ignoreCase = true) ||
                            song.artist.contains(query, ignoreCase = true) ||
                            song.album.contains(query, ignoreCase = true)
                }
                adapter.submitList(filtered)
                // 清空搜索时必须补一次 Service 同步：搜索期间 DB 变化（收藏切换、删歌、
                // 扫描入库）被 collect 的 currentQuery 非空门控跳过，Service 播放列表停在旧状态；
                // 只恢复显示不补同步的话，点新入库的歌会走"追加到队列末尾"分支污染队列顺序
                if (query.isEmpty() && !MusicService.isRestoringState) {
                    val currentServiceIds = MusicService.playlistFlow.value.map { it.id }
                    val newPlaylistIds = filtered.map { it.id }
                    if (newPlaylistIds != currentServiceIds) {
                        playerViewModel.setPlaylist(filtered)
                    }
                }
            }

            override fun afterTextChanged(s: Editable?) {}
        })

        // 清除按钮点击事件（新逻辑）
        clearButton.setOnClickListener {
            if (searchEditText.text.isNotEmpty()) {
                // 有文字：清空文字，保留焦点和清除按钮
                searchEditText.setText("")
                currentQuery = ""   // 重置查询
                // 手动恢复hint并确保光标可见
                if (searchEditText.hasFocus()) {
                    searchEditText.hint = "搜索本地歌曲、歌手"
                }
                // 不清除焦点，不清除按钮，焦点监听已设置可见性，无需再设
            } else {
                // 没有文字：退出搜索状态
                searchEditText.clearFocus()
                // 关闭软键盘
                val imm = requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                imm.hideSoftInputFromWindow(searchEditText.windowToken, 0)
                // 焦点监听会自动将清除按钮隐藏
            }
        }

        // 添加点击监听器使整个搜索框可点击
        binding.root.findViewById<com.google.android.material.card.MaterialCardView>(R.id.searchCardView)?.setOnClickListener {
            searchEditText.requestFocus()
            searchEditText.requestFocusFromTouch()
        }

        // ===== 新增返回键监听 =====
        searchEditText.setOnKeyListener { v, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) {
                // 当搜索框有焦点时，消费返回键事件
                if (searchEditText.hasFocus()) {
                    searchEditText.clearFocus()
                    val imm = requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                    imm.hideSoftInputFromWindow(searchEditText.windowToken, 0)
                    // 焦点监听会自动隐藏清除按钮
                    return@setOnKeyListener true   // 表示事件已被消费
                }
            }
            false   // 未消费，继续传递给 Activity
        }
    }

    // ---------- 歌曲操作 ----------

    // 冷启动时定位到当前播放歌曲所在行（仅定位一次，不干扰用户后续滚动）
    private fun maybeScrollToCurrentSong() {
        if (hasAutoScrolledToCurrent) return
        if (!SettingsPreferences.isScrollToCurrentEnabled(requireContext())) return
        if (currentQuery.isNotEmpty()) return
        val songId = playerViewModel.playerState.value.currentSong?.id ?: -1
        if (songId == -1L) return
        val index = adapter.currentList.indexOfFirst { it.id == songId }
        if (index == -1) return
        hasAutoScrolledToCurrent = true
        binding.recyclerViewSongs.scrollToPosition(index)
    }

    private fun deleteSong(song: Song) {
        MaterialAlertDialogBuilder(requireContext())
            .setIcon(R.drawable.ic_delete)
            .setTitle("删除歌曲")
            .setMessage("确定要删除 ${song.title} 吗？")
            .setPositiveButton("删除") { _, _ ->
                CoverMigration.deleteCoverFiles(requireContext(), song.id)
                AudioTranscoder.deleteCachedTranscode(requireContext(), song.path)
                playerViewModel.removeSongById(song.id)
                ignoreNextPlaylistUpdate = true
                playerViewModel.deleteSongFromDatabase(song)
                if (playerViewModel.playerState.value.currentSong?.id == song.id) {
                    playerViewModel.stopPlayback()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSongInfo(song: Song) {
        val message = buildString {
            append("标题: ${song.title}\n")
            append("艺术家: ${song.artist}\n")
            append("专辑: ${song.album}\n")
            append("时长: ${formatDuration(song.duration)}\n")
            append("路径: ${song.path}")
        }
        MaterialAlertDialogBuilder(requireContext())
            .setIcon(R.drawable.ic_info)
            .setTitle("歌曲信息")
            .setMessage(message)
            .setPositiveButton("确定", null)
            .show()
    }

    private fun toggleFavorite(song: Song) {
        playerViewModel.toggleFavorite(song)
    }

    private fun addToQueue(song: Song) {
        playerViewModel.addToQueue(listOf(song))
    }

    private fun formatDuration(millis: Long): String {
        val minutes = TimeUnit.MILLISECONDS.toMinutes(millis)
        val seconds = TimeUnit.MILLISECONDS.toSeconds(millis) % 60
        return String.format(java.util.Locale.US, "%02d:%02d", minutes, seconds)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}