package org.jellyfin.androidtv.ui.discover

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.Fragment
import androidx.fragment.compose.content
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jellyfin.androidtv.auth.repository.UserRepository
import org.jellyfin.androidtv.ui.base.CircularProgressIndicator
import org.jellyfin.androidtv.ui.base.JellyfinTheme
import org.jellyfin.androidtv.ui.base.ProvideTextStyle
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.button.Button
import org.jellyfin.androidtv.ui.shared.toolbar.MainToolbar
import org.jellyfin.androidtv.ui.shared.toolbar.MainToolbarActiveButton
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpMethod
import org.koin.compose.koinInject
import timber.log.Timber

@Serializable
data class DiscoverItem(
	@SerialName("TmdbId") val tmdbId: Int,
	@SerialName("Type") val type: String,
	@SerialName("Name") val name: String,
	@SerialName("Year") val year: Int? = null,
	@SerialName("Overview") val overview: String? = null,
	@SerialName("PosterUrl") val posterUrl: String? = null,
	@SerialName("BackdropUrl") val backdropUrl: String? = null,
	@SerialName("CommunityRating") val communityRating: Double? = null,
	@SerialName("BecauseOf") val becauseOf: List<String> = emptyList(),
)

@Serializable
data class DiscoverResult(
	@SerialName("ForYou") val forYou: List<DiscoverItem> = emptyList(),
	@SerialName("TrendingMovies") val trendingMovies: List<DiscoverItem> = emptyList(),
	@SerialName("TrendingShows") val trendingShows: List<DiscoverItem> = emptyList(),
	@SerialName("CanSendToPhone") val canSendToPhone: Boolean = false,
)

@Serializable
data class DiscoverTrailer(
	@SerialName("YouTubeKey") val youTubeKey: String,
	@SerialName("Url") val url: String,
)

private val json = Json { ignoreUnknownKeys = true }

// The SDK's raw request blocks, and Android refuses network calls on the main thread
private suspend fun ApiClient.requestOffMainThread(
	method: HttpMethod,
	pathTemplate: String,
	queryParameters: Map<String, Any?> = emptyMap(),
) = withContext(Dispatchers.IO) {
	request(method = method, pathTemplate = pathTemplate, queryParameters = queryParameters)
}

private sealed interface LoadState {
	data object Loading : LoadState
	data object Failed : LoadState
	data class Loaded(val result: DiscoverResult) : LoadState
}

private enum class SendState { Idle, Sending, Sent, Failed }

class DiscoverFragment : Fragment() {
	override fun onCreateView(
		inflater: LayoutInflater,
		container: ViewGroup?,
		savedInstanceState: Bundle?,
	) = content {
		val api = koinInject<ApiClient>()
		val userRepository = koinInject<UserRepository>()
		val scope = rememberCoroutineScope()
		var state by remember { mutableStateOf<LoadState>(LoadState.Loading) }
		var selected by remember { mutableStateOf<DiscoverItem?>(null) }
		var sendState by remember { mutableStateOf(SendState.Idle) }
		var trailer by remember { mutableStateOf<DiscoverTrailer?>(null) }

		// Only offer the button when TMDb has a trailer to stream
		LaunchedEffect(selected) {
			trailer = null
			val item = selected ?: return@LaunchedEffect
			trailer = try {
				val raw = api.requestOffMainThread(
					method = HttpMethod.GET,
					pathTemplate = "/Discover/Trailer",
					queryParameters = mapOf("type" to item.type, "tmdbId" to item.tmdbId),
				)
				json.decodeFromString<DiscoverTrailer>(raw.body.decodeToString())
			} catch (err: Exception) {
				Timber.d(err, "No trailer for %s", item.name)
				null
			}
		}

		fun playTrailer(t: DiscoverTrailer) {
			// The YouTube app first, then anything that opens the web address
			val context = requireContext()
			try {
				context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube:${t.youTubeKey}")))
			} catch (_: ActivityNotFoundException) {
				try {
					context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(t.url)))
				} catch (err: ActivityNotFoundException) {
					Timber.w(err, "Nothing can play the trailer")
				}
			}
		}

		LaunchedEffect(Unit) {
			state = try {
				val userId = userRepository.currentUser.value?.id
				val raw = api.requestOffMainThread(
					method = HttpMethod.GET,
					pathTemplate = "/Discover",
					queryParameters = mapOf("userId" to userId?.toString()),
				)
				LoadState.Loaded(withContext(Dispatchers.Default) { json.decodeFromString<DiscoverResult>(raw.body.decodeToString()) })
			} catch (err: Exception) {
				Timber.w(err, "Could not load Discover")
				LoadState.Failed
			}
		}

		fun sendToPhone(item: DiscoverItem) {
			sendState = SendState.Sending
			scope.launch {
				sendState = try {
					api.requestOffMainThread(
						method = HttpMethod.POST,
						pathTemplate = "/Discover/SendToPhone",
						queryParameters = mapOf(
							"type" to item.type,
							"tmdbId" to item.tmdbId,
							"userId" to userRepository.currentUser.value?.id?.toString(),
						),
					)
					SendState.Sent
				} catch (err: Exception) {
					Timber.w(err, "Could not send %s to the phone", item.name)
					SendState.Failed
				}
			}
		}

		fun hide(item: DiscoverItem, reason: String) {
			val before = state
			if (before is LoadState.Loaded) {
				val keep = { i: DiscoverItem -> !(i.type == item.type && i.tmdbId == item.tmdbId) }
				state = LoadState.Loaded(
					before.result.copy(
						forYou = before.result.forYou.filter(keep),
						trendingMovies = before.result.trendingMovies.filter(keep),
						trendingShows = before.result.trendingShows.filter(keep),
					)
				)
			}
			selected = null
			scope.launch {
				try {
					api.requestOffMainThread(
						method = HttpMethod.POST,
						pathTemplate = "/Discover/Hidden",
						queryParameters = mapOf(
							"type" to item.type,
							"tmdbId" to item.tmdbId,
							"reason" to reason,
							"userId" to userRepository.currentUser.value?.id?.toString(),
						),
					)
				} catch (err: Exception) {
					Timber.w(err, "Could not hide %s", item.name)
					state = before
				}
			}
		}

		// Plain text has no colour of its own here; without this it falls back to black on the dark background
		ProvideTextStyle(JellyfinTheme.typography.default.copy(color = JellyfinTheme.colorScheme.onBackground)) {
			Box(modifier = Modifier.fillMaxSize()) {
				Column(modifier = Modifier.fillMaxSize()) {
					MainToolbar(MainToolbarActiveButton.Discover)

					when (val s = state) {
						LoadState.Loading -> Row(
							verticalAlignment = Alignment.CenterVertically,
							horizontalArrangement = Arrangement.spacedBy(16.dp),
							modifier = Modifier.padding(48.dp),
						) {
							CircularProgressIndicator(modifier = Modifier.size(32.dp))
							Text("Looking for movies and shows you don't have yet…", fontSize = 18.sp)
						}

						LoadState.Failed -> Text(
							"Suggestions could not be loaded.",
							fontSize = 18.sp,
							modifier = Modifier.padding(48.dp),
						)

						is LoadState.Loaded -> DiscoverRows(s.result) { item ->
							sendState = SendState.Idle
							selected = item
						}
					}
				}

				val item = selected
				val loaded = state as? LoadState.Loaded
				if (item != null) {
					DiscoverDetails(
						item = item,
						canSendToPhone = loaded?.result?.canSendToPhone == true,
						sendState = sendState,
						onSend = { sendToPhone(item) },
						onPlayTrailer = trailer?.let { t -> { playTrailer(t) } },
						onHide = { reason -> hide(item, reason) },
						onClose = { selected = null },
					)
				}
			}
		}
	}
}

@Composable
private fun DiscoverRows(result: DiscoverResult, onOpen: (DiscoverItem) -> Unit) {
	val firstFocus = remember { FocusRequester() }
	val rows = listOf(
		Triple("Recommended for you", "Like the movies and shows in your library, favourites first", result.forYou),
		Triple("Trending movies", "Popular this week", result.trendingMovies),
		Triple("Trending shows", "Popular this week", result.trendingShows),
	).filter { it.third.isNotEmpty() }

	LaunchedEffect(rows.isNotEmpty()) {
		if (rows.isNotEmpty()) runCatching { firstFocus.requestFocus() }
	}

	if (rows.isEmpty()) {
		Text("No suggestions right now.", fontSize = 18.sp, modifier = Modifier.padding(48.dp))
		return
	}

	LazyColumn(
		contentPadding = PaddingValues(start = 48.dp, end = 48.dp, top = 8.dp, bottom = 48.dp),
		verticalArrangement = Arrangement.spacedBy(20.dp),
	) {
		rows.forEachIndexed { rowIndex, (title, subtitle, items) ->
			item(key = title) {
				Column {
					Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold)
					Text(subtitle, fontSize = 14.sp, color = JellyfinTheme.colorScheme.listCaption)
					Spacer(Modifier.height(10.dp))
					LazyRow(
						horizontalArrangement = Arrangement.spacedBy(16.dp),
						contentPadding = PaddingValues(vertical = 8.dp, horizontal = 4.dp),
					) {
						items(items, key = { "${it.type}-${it.tmdbId}" }) { item ->
							val isFirst = rowIndex == 0 && item == items.first()
							PosterCard(
								item = item,
								onClick = { onOpen(item) },
								modifier = if (isFirst) Modifier.focusRequester(firstFocus) else Modifier,
							)
						}
					}
				}
			}
		}
	}
}

@Composable
private fun PosterCard(item: DiscoverItem, onClick: () -> Unit, modifier: Modifier = Modifier) {
	val interactionSource = remember { MutableInteractionSource() }
	val focused by interactionSource.collectIsFocusedAsState()
	val shape = RoundedCornerShape(6.dp)

	Column(
		modifier = modifier
			.width(130.dp)
			.onKeyEvent { event ->
				val select = event.key == Key.DirectionCenter || event.key == Key.Enter || event.key == Key.NumPadEnter
				if (select && event.type == KeyEventType.KeyUp) {
					onClick()
					true
				} else {
					false
				}
			}
			.focusable(interactionSource = interactionSource)
			.scale(if (focused) 1.08f else 1f),
	) {
		AsyncImage(
			model = item.posterUrl,
			contentDescription = item.name,
			contentScale = ContentScale.Crop,
			modifier = Modifier
				.fillMaxWidth()
				.aspectRatio(2f / 3f)
				.clip(shape)
				.background(Color(0x33FFFFFF), shape)
				.then(if (focused) Modifier.border(3.dp, Color.White, shape) else Modifier),
		)
		Spacer(Modifier.height(6.dp))
		// A long title scrolls sideways while the card is selected, instead of being cut off
		Text(
			item.name,
			fontSize = 13.sp,
			maxLines = 1,
			softWrap = false,
			overflow = if (focused) TextOverflow.Clip else TextOverflow.Ellipsis,
			modifier = if (focused) Modifier.basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 800) else Modifier,
		)
		Text(
			listOfNotNull(item.year?.toString(), if (item.type == "Series") "Show" else "Movie").joinToString(" · "),
			fontSize = 11.sp,
			color = JellyfinTheme.colorScheme.listCaption,
			maxLines = 1,
		)
	}
}

@Composable
private fun DiscoverDetails(
	item: DiscoverItem,
	canSendToPhone: Boolean,
	sendState: SendState,
	onSend: () -> Unit,
	onPlayTrailer: (() -> Unit)?,
	onHide: (reason: String) -> Unit,
	onClose: () -> Unit,
) {
	val buttonFocus = remember { FocusRequester() }
	BackHandler(onBack = onClose)
	LaunchedEffect(item) { runCatching { buttonFocus.requestFocus() } }

	Box(
		modifier = Modifier
			.fillMaxSize()
			.background(Color.Black),
	) {
		AsyncImage(
			model = item.backdropUrl ?: item.posterUrl,
			contentDescription = null,
			contentScale = ContentScale.Crop,
			modifier = Modifier.fillMaxSize(),
		)
		Box(
			modifier = Modifier
				.fillMaxSize()
				.background(Brush.horizontalGradient(listOf(Color(0xF0000000), Color(0xC0000000), Color(0x40000000)))),
		)

		Row(modifier = Modifier.padding(horizontal = 64.dp, vertical = 56.dp)) {
			AsyncImage(
				model = item.posterUrl,
				contentDescription = null,
				contentScale = ContentScale.Crop,
				modifier = Modifier
					.width(200.dp)
					.aspectRatio(2f / 3f)
					.clip(RoundedCornerShape(8.dp)),
			)
			Spacer(Modifier.width(40.dp))
			Column(modifier = Modifier.width(560.dp)) {
				Text(item.name, fontSize = 32.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
				Spacer(Modifier.height(8.dp))
				Text(
					listOfNotNull(
						if (item.type == "Series") "TV show" else "Movie",
						item.year?.toString(),
						item.communityRating?.takeIf { it > 0 }?.let { "★ %.1f".format(it) },
					).joinToString("   "),
					fontSize = 16.sp,
					color = JellyfinTheme.colorScheme.listCaption,
				)
				Spacer(Modifier.height(16.dp))
				item.overview?.takeIf { it.isNotBlank() }?.let {
					Text(it, fontSize = 16.sp, maxLines = 7, overflow = TextOverflow.Ellipsis)
					Spacer(Modifier.height(12.dp))
				}
				if (item.becauseOf.isNotEmpty()) {
					Text(
						"Suggested because of ${item.becauseOf.joinToString(", ")}.",
						fontSize = 14.sp,
						color = JellyfinTheme.colorScheme.listCaption,
					)
				}
				Spacer(Modifier.height(24.dp))
				Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
					if (onPlayTrailer != null) {
						Button(onClick = onPlayTrailer) { Text("Watch trailer") }
					}
					if (canSendToPhone) {
						Button(
							onClick = { if (sendState == SendState.Idle || sendState == SendState.Failed) onSend() },
							modifier = Modifier.focusRequester(buttonFocus),
						) {
							Text(
								when (sendState) {
									SendState.Idle -> "Send to my phone"
									SendState.Sending -> "Sending…"
									SendState.Sent -> "Sent to your phone"
									SendState.Failed -> "Try again"
								}
							)
						}
					}
					Button(
						onClick = onClose,
						modifier = if (canSendToPhone) Modifier else Modifier.focusRequester(buttonFocus),
					) { Text("Back") }
				}
				Spacer(Modifier.height(12.dp))
				Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
					Button(onClick = { onHide("Watched") }) { Text("Already watched") }
					Button(onClick = { onHide("NotInterested") }) { Text("Not interested") }
				}
				when (sendState) {
					SendState.Sent -> Text(
						"Tap the notification on your phone to pick a download.",
						fontSize = 14.sp,
						modifier = Modifier.padding(top = 12.dp),
					)

					SendState.Failed -> Text(
						"The notification could not be sent.",
						fontSize = 14.sp,
						modifier = Modifier.padding(top = 12.dp),
					)

					else -> Unit
				}
			}
		}
	}
}
