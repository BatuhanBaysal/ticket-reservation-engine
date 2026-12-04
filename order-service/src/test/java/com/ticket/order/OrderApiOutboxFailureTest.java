package com.ticket.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ticket.order.controller.CorrelationIdFilter;

import com.ticket.order.messaging.outbox.OutboxWriter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class OrderApiOutboxFailureTest {

    @MockitoBean
    private OutboxWriter outbox;

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private CorrelationIdFilter filter;

    @Autowired
    private JdbcClient jdbc;

    private MockMvc mockMvc;

    @BeforeEach
    void emptyTheTablesAndBreakTheWriter() {
        jdbc.sql("DELETE FROM orders").update();
        doThrow(new IllegalStateException("boom")).when(outbox).write(any(), any(), any());
        mockMvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
    }

    @Test
    void answers500AsProblemDetail() throws Exception {
        mockMvc.perform(createRequest())
            .andExpect(status().isInternalServerError())
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void hidesTheInternalsOfTheFailure() throws Exception {
        MvcResult result = mockMvc.perform(createRequest()).andReturn();

        String body = result.getResponse().getContentAsString();

        assertThat(body).contains("An unexpected error occurred.").doesNotContain("boom");
    }

    @Test
    void storesNoOrderWhenTheOutboxWriteFails() throws Exception {
        mockMvc.perform(createRequest());

        Long orders = jdbc.sql("SELECT count(*) FROM orders").query(Long.class).single();

        assertThat(orders).isZero();
    }

    private static MockHttpServletRequestBuilder createRequest() {
        return post("/orders")
            .header("Idempotency-Key", "key-1")
            .header("X-Customer-Id", "cust-1")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"eventId\":\"evt-001\",\"seatId\":\"A-12\"}");
    }
}
