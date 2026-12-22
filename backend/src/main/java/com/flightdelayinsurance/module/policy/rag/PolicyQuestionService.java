package com.flightdelayinsurance.module.policy.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.flightdelayinsurance.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.concurrent.Semaphore;

/** 条款问答的进程内入口：限制并发（最多 8 个在途请求），未配置检索服务时返回 503。 */
@Service
public class PolicyQuestionService {
    private static final Logger LOG = LoggerFactory.getLogger(PolicyQuestionService.class);
    private final PolicyRagSettings settings;
    private final PolicyClauseCatalog catalog;
    private final PolicyAnswerService answers;
    private final Semaphore slots = new Semaphore(8);

    @Autowired
    public PolicyQuestionService(Environment environment) {
        this(configuredSettings(environment));
    }

    /** 配置非法时降级为未配置，避免影响航班查询、投保等其他功能。 */
    private static PolicyRagSettings configuredSettings(Environment environment) {
        try {
            return PolicyRagSettings.from(environment::getProperty);
        } catch (RuntimeException e) {
            LOG.warn("条款问答服务配置无效，问答功能已停用：{}", e.getMessage());
            return PolicyRagSettings.from(key -> null);
        }
    }

    PolicyQuestionService(PolicyRagSettings settings) {
        this.settings = settings;
        this.catalog = PolicyClauseCatalog.defaultCatalog();
        this.answers = new PolicyAnswerService(catalog, settings, new PolicyRagQdrantSearch(catalog));
    }

    public boolean configured() {
        return settings.configured();
    }

    /** 供状态自检复用同一份已校验的配置，避免重复解析环境变量。 */
    PolicyRagSettings settings() {
        return settings;
    }

    public boolean chatConfigured() {
        return settings.chat() != null && PolicyRagUtil.has(settings.chat().base())
                && PolicyRagUtil.has(settings.chat().model());
    }

    public int clauseCount() {
        return catalog.entries().size();
    }

    /** POST /api/policy-questions：data 为写入业务事实后的问答输入，返回 answer/mode/citations 等。 */
    @Autowired(required=false)
    private com.flightdelayinsurance.module.analytics.AnalyticsQueries queries;

    public KnowledgeSession knowledge() {
        return new KnowledgeSession(catalog,settings,new PolicyRagQdrantSearch(catalog));
    }

    public ObjectNode ask(JsonNode data) {
        return ask(data,java.util.List.of(),ignored->{});
    }

    public ObjectNode ask(JsonNode data,java.util.List<String> history,java.util.function.Consumer<Object> events) {
        if (!configured())
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "条款服务暂不可用，仍可查看保单快照");
        if (!slots.tryAcquire())
            throw new BusinessException(HttpStatus.TOO_MANY_REQUESTS, "问答正在处理其他请求");
        try {
            return answers.answer(data,history,events,queries);
        } catch (BusinessException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "条款服务暂不可用，仍可查看保单快照");
        } finally {
            slots.release();
        }
    }

    /** 供兼容 /ask 验收接口使用：繁忙返回 null，其余异常交由控制器映射。 */
    ObjectNode askRaw(JsonNode data) {
        if (!slots.tryAcquire()) return null;
        try {
            return answers.answer(data);
        } finally {
            slots.release();
        }
    }
}
