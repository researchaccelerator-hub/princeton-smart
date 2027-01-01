package com.screenlake.recorder.upload

import aws.smithy.kotlin.runtime.InternalApi
import aws.smithy.kotlin.runtime.ServiceErrorMetadata
import aws.smithy.kotlin.runtime.ServiceException
import aws.smithy.kotlin.runtime.http.Headers
import aws.smithy.kotlin.runtime.http.HttpBody
import aws.smithy.kotlin.runtime.http.HttpStatusCode
import aws.smithy.kotlin.runtime.http.response.HttpResponse

/**
 * An AWS SDK for Kotlin service error as the SDK builds one: error code, error type and the HTTP
 * response. Setting the metadata is internal to the SDK, so only tests do it.
 */
@OptIn(InternalApi::class)
internal fun awsServiceError(code: String?, status: Int, type: ServiceException.ErrorType): ServiceException =
    ServiceException("AWS error $code").apply {
        val attributes = sdkErrorMetadata.attributes
        code?.let { attributes[ServiceErrorMetadata.ErrorCode] = it }
        attributes[ServiceErrorMetadata.ErrorType] = type
        attributes[ServiceErrorMetadata.ProtocolResponse] =
            HttpResponse(HttpStatusCode.fromValue(status), Headers.Empty, HttpBody.Empty)
    }
