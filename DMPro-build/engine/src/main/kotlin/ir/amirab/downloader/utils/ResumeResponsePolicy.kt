package ir.amirab.downloader.utils

object ResumeResponsePolicy {

    enum class Action {
        VALIDATE_RANGE,
        REVALIDATE_RESOURCE,
        REFRESH_AUTHORIZED_URL,
        RESOURCE_UNAVAILABLE,
        WAIT_AND_RETRY,
        RETRY_WITH_BACKOFF,
        STOP_WITH_ERROR
    }

    fun evaluate(statusCode: Int): Action {
        return when (statusCode) {

            206 ->
                Action.VALIDATE_RANGE

            200, 412, 416 ->
                Action.REVALIDATE_RESOURCE

            401, 403, 410 ->
                Action.REFRESH_AUTHORIZED_URL

            404 ->
                Action.RESOURCE_UNAVAILABLE

            429 ->
                Action.WAIT_AND_RETRY

            408, 500, 502, 503, 504 ->
                Action.RETRY_WITH_BACKOFF

            else ->
                Action.STOP_WITH_ERROR
        }
    }
}
