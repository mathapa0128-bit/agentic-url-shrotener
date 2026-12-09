package com.manoj.urlshortener.orchestration.api;

import com.manoj.urlshortener.orchestration.approval.ApprovalChoice;

/**
 * The JSON body of a decision. It is deliberately not validated here: the
 * {@code ApprovalResponse} the controller builds from it owns the rules (name and comment
 * length, choice present), so there is one definition of what a valid decision is.
 */
public record ApprovalDecisionRequest(ApprovalChoice choice, String decidedBy, String comment) {
}
