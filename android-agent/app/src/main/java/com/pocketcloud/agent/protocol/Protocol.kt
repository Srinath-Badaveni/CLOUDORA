package com.pocketcloud.agent.protocol

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

object Protocol {
    const val VERSION = "1.0"

    const val DEVICE_REGISTER = "DEVICE_REGISTER"
    const val DEVICE_REGISTER_ACK = "DEVICE_REGISTER_ACK"
    const val HEARTBEAT = "HEARTBEAT"
    const val HEARTBEAT_ACK = "HEARTBEAT_ACK"
    const val STORAGE_STATUS = "STORAGE_STATUS"
    const val GET_STORAGE_STATUS = "GET_STORAGE_STATUS"

    const val LIST_FILES = "LIST_FILES"
    const val FILE_LIST_RESULT = "FILE_LIST_RESULT"
    const val CREATE_FOLDER = "CREATE_FOLDER"
    const val CREATE_FOLDER_RESULT = "CREATE_FOLDER_RESULT"
    const val RENAME_FILE = "RENAME_FILE"
    const val RENAME_FILE_RESULT = "RENAME_FILE_RESULT"
    const val MOVE_FILE = "MOVE_FILE"
    const val MOVE_FILE_RESULT = "MOVE_FILE_RESULT"
    const val DELETE_FILE = "DELETE_FILE"
    const val DELETE_FILE_RESULT = "DELETE_FILE_RESULT"
    const val DELETE_FILES_BATCH = "DELETE_FILES_BATCH"
    const val DELETE_FILES_BATCH_RESULT = "DELETE_FILES_BATCH_RESULT"
    const val GET_THUMBNAIL = "GET_THUMBNAIL"
    const val THUMBNAIL_RESULT = "THUMBNAIL_RESULT"
    const val SYNC_INDEX = "SYNC_INDEX"
    const val INDEX_SYNC = "INDEX_SYNC"
    const val INDEX_SYNC_COMPLETE = "INDEX_SYNC_COMPLETE"

    const val UPLOAD_START = "UPLOAD_START"
    const val UPLOAD_START_ACK = "UPLOAD_START_ACK"
    const val UPLOAD_CHUNK = "UPLOAD_CHUNK"
    const val UPLOAD_PROGRESS = "UPLOAD_PROGRESS"
    const val UPLOAD_COMPLETE = "UPLOAD_COMPLETE"
    const val DOWNLOAD_REQUEST = "DOWNLOAD_REQUEST"
    const val DOWNLOAD_RANGE_REQUEST = "DOWNLOAD_RANGE_REQUEST"
    const val DOWNLOAD_CHUNK = "DOWNLOAD_CHUNK"
    const val DOWNLOAD_COMPLETE = "DOWNLOAD_COMPLETE"
    const val TRANSFER_RESUME = "TRANSFER_RESUME"
    const val TRANSFER_RESUME_RESULT = "TRANSFER_RESUME_RESULT"
    const val TRANSFER_CANCEL = "TRANSFER_CANCEL"
    const val TRANSFER_CANCEL_RESULT = "TRANSFER_CANCEL_RESULT"
    const val STAGE_TO_B2 = "STAGE_TO_B2"
    const val STAGE_TO_B2_RESULT = "STAGE_TO_B2_RESULT"
    const val STAGE_TO_DRIVE_ON_DEMAND = "STAGE_TO_DRIVE_ON_DEMAND"
    const val STAGE_TO_DRIVE_RESULT = "STAGE_TO_DRIVE_RESULT"
    const val STAGE_TO_DRIVE_READY = "STAGE_TO_DRIVE_READY"
    const val P2P_OFFER = "P2P_OFFER"
    const val P2P_ANSWER = "P2P_ANSWER"
    const val P2P_ICE_CANDIDATE = "P2P_ICE_CANDIDATE"
    const val DELIVERY_AVAILABLE = "DELIVERY_AVAILABLE"
    const val DELIVERY_ACK = "DELIVERY_ACK"

    data class BinaryFrame(val header: JSONObject, val payload: ByteArray)

    fun encodeBinaryFrame(header: JSONObject, chunk: ByteArray, chunkLength: Int = chunk.size): ByteArray {
        val headerBytes = header.toString().toByteArray(Charsets.UTF_8)
        val out = ByteBuffer.allocate(4 + headerBytes.size + chunkLength)
            .order(ByteOrder.BIG_ENDIAN)
        out.putInt(headerBytes.size)
        out.put(headerBytes)
        out.put(chunk, 0, chunkLength)
        return out.array()
    }

    fun decodeBinaryFrame(raw: ByteArray): BinaryFrame {
        if (raw.size < 4) throw IllegalArgumentException("Malformed binary frame")
        val headerLen = ByteBuffer.wrap(raw, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        if (headerLen <= 0 || 4 + headerLen > raw.size) {
            throw IllegalArgumentException("Invalid binary frame header length: $headerLen")
        }
        val headerStr = String(raw, 4, headerLen, Charsets.UTF_8)
        val payload = raw.copyOfRange(4 + headerLen, raw.size)
        return BinaryFrame(JSONObject(headerStr), payload)
    }
}
