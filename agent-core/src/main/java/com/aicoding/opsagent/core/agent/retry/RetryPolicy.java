package com.aicoding.opsagent.core.agent.retry;

import com.openai.errors.BadRequestException;
import com.openai.errors.InternalServerException;
import com.openai.errors.NotFoundException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIRetryableException;
import com.openai.errors.OpenAIServiceException;
import com.openai.errors.PermissionDeniedException;
import com.openai.errors.RateLimitException;
import com.openai.errors.UnauthorizedException;
import org.springframework.web.client.RestClientResponseException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.function.Predicate;

/**
 * 集中判断"这个异常该不该重试"。
 *
 * <p>可重试：限流 429、5xx、连接失败、读写超时、OpenAI SDK 标记为 retryable 的异常；
 * 不可重试：400/401/403/404 等客户端错误。
 * 更换模型厂商时只需要改这个类，Agent 循环不用动。
 */
public final class RetryPolicy {

    private RetryPolicy() {
    }

    public static boolean isRetryable(Throwable error) {
        if (contains(error, t -> t instanceof BadRequestException
                || t instanceof UnauthorizedException
                || t instanceof PermissionDeniedException
                || t instanceof NotFoundException
                || t instanceof IllegalArgumentException)) {
            return false;
        }
        return contains(error, t ->
                t instanceof OpenAIRetryableException
                        || t instanceof RateLimitException
                        || t instanceof InternalServerException
                        || t instanceof OpenAIIoException
                        || t instanceof SocketTimeoutException
                        || t instanceof ConnectException
                        || t instanceof HttpTimeoutException
                        || t instanceof java.io.IOException
                        || (t instanceof RestClientResponseException response && isRetryableStatus(response.getStatusCode().value()))
                        || (t instanceof OpenAIServiceException service
                            && isRetryableStatus(service.statusCode())));
    }

    /** 是否是限流（用于把响应映射成 429，而不是笼统的 502） */
    public static boolean isRateLimited(Throwable error) {
        return contains(error, t ->
                t instanceof RateLimitException
                        || (t instanceof OpenAIServiceException service && service.statusCode() == 429)
                        || (t instanceof RestClientResponseException response && response.getStatusCode().value() == 429));
    }

    private static boolean isRetryableStatus(int status) {
        return status == 429 || status >= 500;
    }

    /** 沿 cause 链查找，防止 SDK 把真实异常包了一层；同时避免 cause 自引用死循环 */
    private static boolean contains(Throwable error, Predicate<Throwable> predicate) {
        for (Throwable current = error; current != null; ) {
            if (predicate.test(current)) {
                return true;
            }
            Throwable cause = current.getCause();
            if (cause == current) {
                break;
            }
            current = cause;
        }
        return false;
    }
}
