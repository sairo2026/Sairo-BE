package com.sairo.be.domain.contract.entity;

/** 요청으로 받은 당사자 한 명이다. partyId는 기존 당사자 정정에 쓰고 sequenceNo는 체결 후 정정에서만 쓴다. */
public record PartyInput(
    Long partyId, Integer sequenceNo, String name, String phone, Long customerId) {}
