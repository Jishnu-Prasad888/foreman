package dbo.controller

/** Maps to an HTTP error response with a JSON {"error": ...} body. */
class ApiException extends RuntimeException {
    final int status

    ApiException(int status, String message) {
        super(message)
        this.status = status
    }
}
