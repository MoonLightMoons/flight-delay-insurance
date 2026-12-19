package com.flightdelayinsurance.module.policy.rag;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.web.ServerProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PolicyRagAskControllerTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ServerProperties.class)
    static class ServerConfiguration {}

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ServerConfiguration.class, PolicyRagAskController.class)
            .withBean(PolicyQuestionService.class, () -> {
                PolicyQuestionService service = mock(PolicyQuestionService.class);
                when(service.configured()).thenReturn(true);
                when(service.clauseCount()).thenReturn(25);
                when(service.askRaw(any())).thenReturn(PolicyRagUtil.JSON.createObjectNode().put("mode", "CITED_EXTRACT"));
                return service;
            });

    @Test
    void compatibilityEndpointIsDisabledOutsideDedicatedProfileEvenWhenEnabled() {
        for (String profile : new String[]{"default", "business", "policy-demo", "policy-preview",
                "rag-acceptance,business", "rag-acceptance,policy-demo", "rag-acceptance,policy-preview"}) {
            runner.withPropertyValues("spring.profiles.active=" + profile, "policy.rag.ask-api=true",
                            "server.address=0.0.0.0")
                    .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(PolicyRagAskController.class));
        }
    }

    @Test
    void acceptanceProfileStillRequiresExplicitEnablement() {
        runner.withPropertyValues("spring.profiles.active=rag-acceptance", "server.address=127.0.0.1")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(PolicyRagAskController.class));
    }

    @Test
    void rejectsImplicitWildcardAndNonLoopbackBinding() {
        for (String address : new String[]{"", "0.0.0.0", "::", "192.0.2.1"}) {
            ApplicationContextRunner acceptance = runner.withPropertyValues(
                    "spring.profiles.active=rag-acceptance", "policy.rag.ask-api=true");
            if (!address.isEmpty()) acceptance = acceptance.withPropertyValues("server.address=" + address);
            acceptance.run(context -> assertThat(context).hasFailed()
                    .getFailure().hasRootCauseMessage("条款问答验收接口必须显式绑定本机回环地址（server.address）"));
        }
    }

    @Test
    void loopbackAcceptancePreservesCompatibilityContract() {
        for (String address : new String[]{"127.0.0.1", "::1"}) {
            runner.withPropertyValues("spring.profiles.active=rag-acceptance", "policy.rag.ask-api=true",
                            "server.address=" + address)
                    .run(context -> {
                        assertThat(context).hasNotFailed().hasSingleBean(PolicyRagAskController.class);
                        var mvc = MockMvcBuilders.standaloneSetup(context.getBean(PolicyRagAskController.class)).build();
                        mvc.perform(get("/health")).andExpect(status().isOk()).andExpect(jsonPath("$.count").value(25));
                        mvc.perform(post("/ask").contentType("application/json").content("{\"question\":\"延误多久赔偿？\"}"))
                                .andExpect(status().isOk()).andExpect(jsonPath("$.mode").value("CITED_EXTRACT"));
                        mvc.perform(post("/ask").contentType("application/json").content("{"))
                                .andExpect(status().isBadRequest());
                    });
        }
    }
}
