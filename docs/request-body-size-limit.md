# HTTP request body size limit

The API enforces a 1 MiB maximum request body by default (`s3.http.max-request-body-bytes`), configurable with `S3_HTTP_MAX_REQUEST_BODY_BYTES`. The servlet filter applies the limit to fixed-length and chunked requests before MVC controllers or business services run. Oversized requests receive a generic `413 Payload Too Large` Problem Details response; the body is not logged or passed downstream.
