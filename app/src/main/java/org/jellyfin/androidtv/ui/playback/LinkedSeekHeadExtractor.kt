package org.jellyfin.androidtv.ui.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractorInput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import java.io.EOFException

private const val ID_EBML = 0x1A45DFA3L
private const val ID_SEGMENT = 0x18538067L
private const val ID_SEEK_HEAD = 0x114D9B74L
private const val ID_SEEK = 0x4DBBL
private const val ID_SEEK_ID = 0x53ABL
private const val ID_SEEK_POSITION = 0x53ACL
private const val ID_CUES = 0x1C53BB6BL
private const val ID_VOID = 0xECL
private const val ID_CRC32 = 0xBFL

private const val MAX_ELEMENT_ID_LENGTH = 4
private const val MAX_SEEK_HEAD_SIZE = 4096L
private const val MAX_SKIP_SIZE = 65536L

/**
 * Adds support for Matroska files where the first SeekHead does not list the Cues (the seek index) but links to a
 * second SeekHead, usually at the end of the file, that does. Media3 ignores that link and reports such files as not
 * seekable.
 */
@OptIn(UnstableApi::class)
class LinkedSeekHeadExtractorsFactory(
	private var factory: ExtractorsFactory,
) : ExtractorsFactory {
	override fun createExtractors(): Array<Extractor> = factory.createExtractors().wrapMatroska()

	override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
		factory.createExtractors(uri, responseHeaders).wrapMatroska()

	@Deprecated("Deprecated in Java")
	@Suppress("DEPRECATION")
	override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean) = apply {
		factory = factory.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
	}

	override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory) = apply {
		factory = factory.setSubtitleParserFactory(subtitleParserFactory)
	}

	override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int) = apply {
		factory = factory.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies)
	}

	override fun setParseHagcMetadata(parseHagcMetadata: Boolean) = apply {
		factory = factory.setParseHagcMetadata(parseHagcMetadata)
	}

	private fun Array<Extractor>.wrapMatroska(): Array<Extractor> = Array(size) { index ->
		val extractor = this[index]
		if (extractor.underlyingImplementation is MatroskaExtractor) LinkedSeekHeadExtractor(extractor) else extractor
	}
}

/**
 * Looks up the position of the Cues in the linked SeekHead before the wrapped extractor starts, then shows the wrapped
 * extractor a first SeekHead in which the link is replaced by an entry for the Cues.
 */
@OptIn(UnstableApi::class)
class LinkedSeekHeadExtractor(
	private val extractor: Extractor,
) : Extractor by extractor {
	private enum class State { READ_FIRST, READ_LINKED, DONE }

	/** An entry in the SeekHead, [positionOffset] is where the value of its position starts in the SeekHead content. */
	private class Entry(val id: Long, val idOffset: Int, val position: Long, val positionOffset: Int, val positionLength: Int)
	private class Link(val segmentStart: Long, val linkedPosition: Long, val contentPosition: Long, val content: ByteArray, val entry: Entry)
	private class Patch(val position: Long, val data: ByteArray)

	private var state = State.READ_FIRST
	private var link: Link? = null
	private var patch: Patch? = null

	override fun getSniffFailureDetails() = extractor.sniffFailureDetails
	override fun getUnderlyingImplementation(): Extractor = extractor.underlyingImplementation

	override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
		if (state == State.READ_FIRST) {
			link = if (input.position == 0L) findLink(input) else null
			state = if (link != null) State.READ_LINKED else State.DONE
		}

		if (state == State.READ_LINKED) {
			val link = requireNotNull(link)
			if (input.position != link.linkedPosition) {
				seekPosition.position = link.linkedPosition
				return Extractor.RESULT_SEEK
			}

			patch = createPatch(input, link)
			state = State.DONE
			seekPosition.position = 0
			return Extractor.RESULT_SEEK
		}

		val patch = patch
		return when {
			patch != null && input.position < patch.position + patch.data.size -> extractor.read(PatchedInput(input, patch), seekPosition)
			else -> extractor.read(input, seekPosition)
		}
	}

	/** Peeks at the start of the file, returns null when the Cues are listed normally or there is no usable link. */
	private fun findLink(input: ExtractorInput): Link? = try {
		input.resetPeekPosition()
		findLinkInternal(input)
	} catch (_: EOFException) {
		null
	} finally {
		input.resetPeekPosition()
	}

	private fun findLinkInternal(input: ExtractorInput): Link? {
		if (input.peekVint(keepMarker = true) != ID_EBML) return null
		val headerSize = input.peekVint(keepMarker = false)
		if (headerSize !in 0..MAX_SKIP_SIZE) return null
		input.advancePeekPosition(headerSize.toInt())

		if (input.peekVint(keepMarker = true) != ID_SEGMENT) return null
		input.peekVint(keepMarker = false)
		val segmentStart = input.peekPosition

		while (true) {
			val id = input.peekVint(keepMarker = true)
			val size = input.peekVint(keepMarker = false)

			if (id == ID_SEEK_HEAD) {
				if (size !in 0..MAX_SEEK_HEAD_SIZE) return null
				val contentPosition = input.peekPosition
				val content = ByteArray(size.toInt())
				input.peekFully(content, 0, content.size)

				val entries = parseSeekHead(content)
				if (entries.any { it.id == ID_CUES }) return null
				val entry = entries.firstOrNull { it.id == ID_SEEK_HEAD } ?: return null
				val linkedPosition = segmentStart + entry.position
				// Opening a stream past its end is an error, so the length has to be known
				if (input.length == C.LENGTH_UNSET.toLong() || linkedPosition !in contentPosition + size..<input.length) return null
				return Link(segmentStart, linkedPosition, contentPosition, content, entry)
			}

			if ((id != ID_VOID && id != ID_CRC32) || size !in 0..MAX_SKIP_SIZE) return null
			input.advancePeekPosition(size.toInt())
		}
	}

	private fun createPatch(input: ExtractorInput, link: Link): Patch? = try {
		input.resetPeekPosition()
		val id = input.peekVint(keepMarker = true)
		val size = if (id == ID_SEEK_HEAD) input.peekVint(keepMarker = false) else -1

		if (size !in 0..MAX_SEEK_HEAD_SIZE) null
		else {
			val content = ByteArray(size.toInt())
			input.peekFully(content, 0, content.size)

			val cues = parseSeekHead(content).firstOrNull { it.id == ID_CUES }
			val fits = cues != null && (link.entry.positionLength >= Long.SIZE_BYTES || cues.position shr (link.entry.positionLength * 8) == 0L)
			if (cues == null || !fits || link.segmentStart + cues.position >= input.length) null
			else {
				val data = link.content.copyOf()
				data.putLong(link.entry.idOffset, MAX_ELEMENT_ID_LENGTH, ID_CUES)
				data.putLong(link.entry.positionOffset, link.entry.positionLength, cues.position)
				Patch(link.contentPosition, data)
			}
		}
	} catch (_: EOFException) {
		null
	} finally {
		input.resetPeekPosition()
	}

	private fun parseSeekHead(content: ByteArray): List<Entry> = buildList {
		content.forEachElement(0, content.size) { id, start, end ->
			if (id != ID_SEEK) return@forEachElement

			var seekId = -1L
			var seekIdOffset = -1
			var position = -1L
			var positionOffset = -1
			var positionLength = 0
			content.forEachElement(start, end) { childId, childStart, childEnd ->
				val length = childEnd - childStart
				if (childId == ID_SEEK_ID && length == MAX_ELEMENT_ID_LENGTH) {
					seekId = content.getLong(childStart, length)
					seekIdOffset = childStart
				} else if (childId == ID_SEEK_POSITION && length in 1..Long.SIZE_BYTES) {
					position = content.getLong(childStart, length)
					positionOffset = childStart
					positionLength = length
				}
			}
			if (seekIdOffset >= 0 && position >= 0) add(Entry(seekId, seekIdOffset, position, positionOffset, positionLength))
		}
	}

	private inline fun ByteArray.forEachElement(start: Int, end: Int, action: (id: Long, start: Int, end: Int) -> Unit) {
		var offset = start
		while (offset < end) {
			val idLength = vintLength(this[offset])
			if (idLength > MAX_ELEMENT_ID_LENGTH || offset + idLength >= end) return
			val id = getLong(offset, idLength)
			offset += idLength

			val sizeLength = vintLength(this[offset])
			if (sizeLength > Long.SIZE_BYTES || offset + sizeLength > end) return
			val size = getLong(offset, sizeLength) and vintMask(sizeLength)
			offset += sizeLength

			if (size > end - offset) return
			action(id, offset, offset + size.toInt())
			offset += size.toInt()
		}
	}

	/** Returns -1 for an invalid value, an unknown size becomes a value that is too large to be accepted. */
	private fun ExtractorInput.peekVint(keepMarker: Boolean): Long {
		val buffer = ByteArray(Long.SIZE_BYTES)
		peekFully(buffer, 0, 1)
		val length = vintLength(buffer[0])
		if (length > Long.SIZE_BYTES) return -1
		peekFully(buffer, 1, length - 1)
		val value = buffer.getLong(0, length)
		return when {
			keepMarker -> value
			value and vintMask(length) == vintMask(length) -> Long.MAX_VALUE
			else -> value and vintMask(length)
		}
	}

	private fun vintLength(firstByte: Byte): Int = (firstByte.toInt() and 0xFF).countLeadingZeroBits() - 24 + 1
	private fun vintMask(length: Int): Long = (1L shl (length * 7)) - 1

	private fun ByteArray.getLong(offset: Int, length: Int): Long {
		var value = 0L
		for (i in offset..<offset + length) value = (value shl 8) or (this[i].toLong() and 0xFF)
		return value
	}

	private fun ByteArray.putLong(offset: Int, length: Int, value: Long) {
		for (i in 0..<length) this[offset + i] = (value ushr ((length - 1 - i) * 8)).toByte()
	}

	private class PatchedInput(input: ExtractorInput, private val patch: Patch) : ForwardingExtractorInput(input) {
		override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
			val start = position
			return super.read(buffer, offset, length).also { count -> apply(buffer, offset, count, start) }
		}

		override fun readFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
			val start = position
			return super.readFully(target, offset, length, allowEndOfInput).also { success -> if (success) apply(target, offset, length, start) }
		}

		override fun readFully(target: ByteArray, offset: Int, length: Int) {
			val start = position
			super.readFully(target, offset, length)
			apply(target, offset, length, start)
		}

		override fun peek(target: ByteArray, offset: Int, length: Int): Int {
			val start = peekPosition
			return super.peek(target, offset, length).also { count -> apply(target, offset, count, start) }
		}

		override fun peekFully(target: ByteArray, offset: Int, length: Int, allowEndOfInput: Boolean): Boolean {
			val start = peekPosition
			return super.peekFully(target, offset, length, allowEndOfInput).also { success -> if (success) apply(target, offset, length, start) }
		}

		override fun peekFully(target: ByteArray, offset: Int, length: Int) {
			val start = peekPosition
			super.peekFully(target, offset, length)
			apply(target, offset, length, start)
		}

		/** Replaces the part of the [count] bytes in [buffer], which came from [start] in the file, that is patched. */
		private fun apply(buffer: ByteArray, offset: Int, count: Int, start: Long) {
			val from = maxOf(start, patch.position)
			val to = minOf(start + count, patch.position + patch.data.size)
			if (from >= to) return
			patch.data.copyInto(buffer, offset + (from - start).toInt(), (from - patch.position).toInt(), (to - patch.position).toInt())
		}
	}
}
