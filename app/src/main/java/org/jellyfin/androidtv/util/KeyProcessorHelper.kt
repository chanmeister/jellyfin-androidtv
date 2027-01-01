package org.jellyfin.androidtv.util

import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.auth.repository.UserRepository
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemRefreshApi
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFilter
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MetadataRefreshMode
import org.jellyfin.sdk.model.api.SortOrder
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.util.UUID

/** Item types that come from files on disk, so the server can look for new and changed files in them. */
private val scannableTypes = setOf(
	BaseItemKind.COLLECTION_FOLDER,
	BaseItemKind.FOLDER,
	BaseItemKind.SERIES,
	BaseItemKind.SEASON,
	BaseItemKind.EPISODE,
	BaseItemKind.MOVIE,
	BaseItemKind.VIDEO,
	BaseItemKind.MUSIC_VIDEO,
	BaseItemKind.TRAILER,
	BaseItemKind.MUSIC_ARTIST,
	BaseItemKind.MUSIC_ALBUM,
	BaseItemKind.AUDIO,
	BaseItemKind.AUDIO_BOOK,
	BaseItemKind.BOOK,
	BaseItemKind.PHOTO_ALBUM,
	BaseItemKind.PHOTO,
)

/** Only administrators may start a scan; the server refuses it for everyone else. */
fun FragmentActivity.canScanForNewFiles(item: BaseItemDto): Boolean {
	val userRepository by inject<UserRepository>()

	return userRepository.currentUser.value?.policy?.isAdministrator == true && item.type in scannableTypes
}

/** Asks the server to look for new and updated files in this item and everything inside it. */
fun FragmentActivity.scanForNewFiles(itemId: UUID) {
	val api by inject<ApiClient>()

	lifecycleScope.launch {
		val message = runCatching {
			withContext(Dispatchers.IO) {
				api.itemRefreshApi.refreshItem(
					itemId = itemId,
					metadataRefreshMode = MetadataRefreshMode.DEFAULT,
					imageRefreshMode = MetadataRefreshMode.DEFAULT,
				)
			}
		}.fold(
			onSuccess = { R.string.msg_scan_for_new_files_started },
			onFailure = { error ->
				Timber.e(error, "Error trying to scan for new files")
				R.string.msg_scan_for_new_files_failed
			},
		)

		Toast.makeText(this@scanForNewFiles, message, Toast.LENGTH_LONG).show()
	}
}

fun FragmentActivity.playFirstUnwatchedItem(parentId: UUID) {
	val api by inject<ApiClient>()
	val playbackHelper by inject<PlaybackHelper>()

	lifecycleScope.launch(Dispatchers.IO) {
		runCatching {
			api.itemsApi.getItems(
				parentId = parentId,
				recursive = true,
				isMissing = false,
				sortBy = setOf(ItemSortBy.SORT_NAME),
				sortOrder = setOf(SortOrder.ASCENDING),
				limit = 1,
				excludeItemTypes = setOf(),
				filters = setOf(ItemFilter.IS_UNPLAYED),
			)
		}.fold(
			onSuccess = { response ->
				val item = response.content.items?.firstOrNull()
				withContext(Dispatchers.Main) {
					if (item == null) {
						Toast.makeText(
							this@playFirstUnwatchedItem,
							R.string.msg_no_items,
							Toast.LENGTH_LONG
						).show()
					} else {
						playbackHelper.retrieveAndPlay(item.id, false, this@playFirstUnwatchedItem)
					}
				}
			},
			onFailure = { error ->
				Timber.e(error, "Error trying to play first unwatched")
				Toast.makeText(
					this@playFirstUnwatchedItem,
					R.string.msg_video_playback_error,
					Toast.LENGTH_LONG
				).show()
			},
		)
	}
}
