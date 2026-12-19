package com.flightdelayinsurance.module.policy.rag;

/** 条款检索或模型服务调用失败。携带上游 HTTP 状态码时沿用原服务的错误语义。 */
public class PolicyRagException extends RuntimeException {
    private final Integer status;

    public PolicyRagException(String message) {
        super(message);
        this.status = null;
    }

    public PolicyRagException(String message, int status) {
        super(message);
        this.status = status;
    }

    public Integer status() {
        return status;
    }
}
