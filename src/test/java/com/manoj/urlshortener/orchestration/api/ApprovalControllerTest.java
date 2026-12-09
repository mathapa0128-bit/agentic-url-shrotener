package com.manoj.urlshortener.orchestration.api;

import com.manoj.urlshortener.orchestration.approval.ApprovalBoard;
import com.manoj.urlshortener.orchestration.approval.ApprovalChoice;
import com.manoj.urlshortener.orchestration.approval.ApprovalResponse;
import com.manoj.urlshortener.orchestration.approval.PendingApproval;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(ApprovalController.class)
@TestPropertySource(properties = "orchestration.approvals.token=s3cret")
class ApprovalControllerTest {

	private static final String TOKEN = "X-Approval-Token";
	private static final String DECIDE = "/api/v1/approvals/run-1/B/decision";

	@Autowired
	private MockMvc mockMvc;

	@MockitoBean
	private ApprovalBoard board;

	@Test
	void listsPendingApprovals() throws Exception {
		when(board.pending()).thenReturn(List
				.of(new PendingApproval("run-1", "B", "deploy to prod", Instant.parse("2026-01-01T00:00:00Z"))));

		mockMvc.perform(get("/api/v1/approvals").header(TOKEN, "s3cret"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$[0].runId").value("run-1"))
				.andExpect(jsonPath("$[0].nodeId").value("B"))
				.andExpect(jsonPath("$[0].reason").value("deploy to prod"));
	}

	@Test
	void decisionIsPassedToTheBoardAndReturns204() throws Exception {
		when(board.decide(eq("run-1"), eq("B"), any())).thenReturn(true);

		mockMvc.perform(post(DECIDE).header(TOKEN, "s3cret").contentType(MediaType.APPLICATION_JSON)
						.content("{\"choice\":\"REQUEST_CHANGES\",\"decidedBy\":\"alice\",\"comment\":\"use https\"}"))
				.andExpect(status().isNoContent());

		ArgumentCaptor<ApprovalResponse> captor = ArgumentCaptor.forClass(ApprovalResponse.class);
		verify(board).decide(eq("run-1"), eq("B"), captor.capture());
		assertThat(captor.getValue().choice()).isEqualTo(ApprovalChoice.REQUEST_CHANGES);
		assertThat(captor.getValue().decidedBy()).isEqualTo("alice");
		assertThat(captor.getValue().comment()).isEqualTo("use https");
	}

	@Test
	void decisionForSomethingNotWaitingReturns404() throws Exception {
		when(board.decide(any(), any(), any())).thenReturn(false);

		mockMvc.perform(post(DECIDE).header(TOKEN, "s3cret").contentType(MediaType.APPLICATION_JSON)
						.content("{\"choice\":\"APPROVE\",\"decidedBy\":\"alice\"}"))
				.andExpect(status().isNotFound());
	}

	@Test
	void missingOrWrongTokenIsRejectedWith401AndNothingIsDecided() throws Exception {
		mockMvc.perform(get("/api/v1/approvals")).andExpect(status().isUnauthorized());
		mockMvc.perform(get("/api/v1/approvals").header(TOKEN, "wrong")).andExpect(status().isUnauthorized());
		mockMvc.perform(post(DECIDE).header(TOKEN, "wrong").contentType(MediaType.APPLICATION_JSON)
						.content("{\"choice\":\"APPROVE\",\"decidedBy\":\"alice\"}"))
				.andExpect(status().isUnauthorized());

		verify(board, never()).decide(any(), any(), any());
	}

	@Test
	void invalidDecisionsReturn400() throws Exception {
		String[] bodies = { "{\"decidedBy\":\"alice\"}", // no choice
				"{\"choice\":\"APPROVE\"}", // no name
				"{\"choice\":\"APPROVE\",\"decidedBy\":\"alice\",\"comment\":\"" + "x".repeat(1001) + "\"}",
				"{\"choice\":\"MAYBE\",\"decidedBy\":\"alice\"}", // unknown choice
				"not json" };
		for (String body : bodies) {
			mockMvc.perform(post(DECIDE).header(TOKEN, "s3cret").contentType(MediaType.APPLICATION_JSON).content(body))
					.andExpect(status().isBadRequest());
		}

		verify(board, never()).decide(any(), any(), any());
	}
}
