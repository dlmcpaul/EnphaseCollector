package com.hz.services;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class InfluxHttpClientTest {

	@Test
	void namesAreEscapedForLineProtocolAndInfluxQL() {
		assertThat(InfluxHttpClient.line("a b,c\"d\\e", new BigDecimal("1E+2"), 5)).isEqualTo("a\\ b\\,c\"d\\e value=1E+2 5");
		assertThat(InfluxHttpClient.identifier("a\\b\"c")).isEqualTo("\"a\\\\b\\\"c\"");
	}
}
