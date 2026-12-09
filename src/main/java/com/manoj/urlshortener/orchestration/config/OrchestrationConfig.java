package com.manoj.urlshortener.orchestration.config;

import com.manoj.urlshortener.orchestration.approval.ApprovalBoard;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OrchestrationConfig {

	/** One board per application: runs register requests here and the REST layer decides them. */
	@Bean
	public ApprovalBoard approvalBoard() {
		return new ApprovalBoard();
	}
}
