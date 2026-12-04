package com.papertrace.business.api;

import com.papertrace.business.service.QuestionApplicationService.QuestionServiceException;
import jakarta.servlet.http.HttpServletRequest;

/** 读取本次请求的官方生成密钥，不保存到共享状态或请求DTO。 */
public final class GenerationCredentials {
    public static final String HEADER = "X-DeepSeek-Api-Key";

    private GenerationCredentials() { }

    /** 拒绝重复、空白、控制字符及超长密钥，错误不携带输入。 */
    public static String read(HttpServletRequest request) {
        var values = request.getHeaders(HEADER);
        if (!values.hasMoreElements()) return null;
        String key = values.nextElement();
        if (values.hasMoreElements() || key.isEmpty() || key.length() > 512
                || key.chars().anyMatch(c -> c < 33 || c > 126)) {
            throw new QuestionServiceException("invalid_api_key", 400, null, null);
        }
        return key;
    }
}
