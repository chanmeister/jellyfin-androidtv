package org.jellyfin.androidtv.ui.playback

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

private const val EBML = 0x1A45DFA3L
private const val SEGMENT = 0x18538067L
private const val SEEK_HEAD = 0x114D9B74L
private const val CUES = 0x1C53BB6BL
private const val INFO = 0x1549A966L

private fun bytes(value: Long, length: Int) = ByteArray(length) { (value ushr ((length - 1 - it) * 8)).toByte() }
private fun element(id: Long, content: ByteArray): ByteArray {
	val idLength = (1..4).first { id ushr (it * 8) == 0L }
	return bytes(id, idLength) + bytes(content.size.toLong() or (1L shl 28), 4) + content
}

private fun seekHead(vararg entries: Pair<Long, Long>) = element(
	SEEK_HEAD,
	entries.fold(byteArrayOf()) { all, (id, position) ->
		all + element(0x4DBB, element(0x53AB, bytes(id, 4)) + element(0x53AC, bytes(position, 5)))
	},
)

private fun file(vararg elements: ByteArray) =
	element(EBML, ByteArray(20)) + element(SEGMENT, elements.fold(byteArrayOf()) { all, element -> all + element })

/** Reads the whole file in small steps and keeps what it was given. */
private class RecordingExtractor : Extractor {
	var data = byteArrayOf()
	override fun sniff(input: ExtractorInput) = true
	override fun init(output: ExtractorOutput) = Unit
	override fun seek(position: Long, timeUs: Long) = Unit
	override fun release() = Unit
	override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
		val buffer = ByteArray(7)
		val count = input.read(buffer, 0, buffer.size)
		if (count == C.RESULT_END_OF_INPUT) return Extractor.RESULT_END_OF_INPUT
		data += buffer.copyOf(count)
		return Extractor.RESULT_CONTINUE
	}
}

private fun open(file: ByteArray, position: Long): ExtractorInput {
	var offset = position.toInt()
	val reader = DataReader { buffer, start, length ->
		val count = minOf(length, file.size - offset)
		if (count <= 0) C.RESULT_END_OF_INPUT
		else {
			file.copyInto(buffer, start, offset, offset + count)
			offset += count
			count
		}
	}
	return DefaultExtractorInput(reader, position, file.size.toLong())
}

/** Returns what the wrapped extractor was given and the positions that were jumped to. */
private fun play(file: ByteArray): Pair<List<Byte>, List<Long>> {
	val recorder = RecordingExtractor()
	val extractor = LinkedSeekHeadExtractor(recorder)
	val holder = PositionHolder()
	val jumps = mutableListOf<Long>()
	var input = open(file, 0)
	while (true) {
		when (extractor.read(input, holder)) {
			Extractor.RESULT_END_OF_INPUT -> return recorder.data.toList() to jumps
			Extractor.RESULT_SEEK -> {
				jumps += holder.position
				input = open(file, holder.position)
			}
		}
	}
}

class LinkedSeekHeadExtractorTests : FunSpec({
	val body = element(INFO, ByteArray(300) { it.toByte() })
	val cues = element(CUES, ByteArray(50))
	val firstSize = seekHead(SEEK_HEAD to 0L).size.toLong()
	val cuesPosition = firstSize + body.size
	val linkedPosition = cuesPosition + cues.size
	val segmentStart = (file().size).toLong()

	test("The link to a second SeekHead is replaced by the position of the Cues") {
		val linked = seekHead(INFO to firstSize, CUES to cuesPosition)
		val (data, jumps) = play(file(seekHead(SEEK_HEAD to linkedPosition), body, cues, linked))

		jumps shouldBe listOf(segmentStart + linkedPosition, 0L)
		data shouldBe file(seekHead(CUES to cuesPosition), body, cues, linked).toList()
	}

	test("A file that lists its Cues normally is not changed") {
		val file = file(seekHead(CUES to cuesPosition), body, cues)
		play(file) shouldBe (file.toList() to emptyList<Long>())
	}

	test("A link past the end of an incomplete file is ignored") {
		val file = file(seekHead(SEEK_HEAD to 1_000_000L), body)
		play(file) shouldBe (file.toList() to emptyList<Long>())
	}

	test("A link to something else plays the file unchanged") {
		val file = file(seekHead(SEEK_HEAD to firstSize), body, cues)
		play(file) shouldBe (file.toList() to listOf(segmentStart + firstSize, 0L))
	}

	test("A second SeekHead that is cut off plays the file unchanged") {
		val complete = file(seekHead(SEEK_HEAD to linkedPosition), body, cues, seekHead(CUES to cuesPosition))
		val file = complete.copyOf(complete.size - 10)
		play(file) shouldBe (file.toList() to listOf(segmentStart + linkedPosition, 0L))
	}
})
