package com.hz.configuration;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;

/**
 * The migration from InfluxDB 1.8 exists only when a 2.x token and a migration source are configured.
 * Used together with the influxdb profile.
 */
public class InfluxMigrationEnabled implements Condition {

	@Override
	public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
		Binder binder = Binder.get(context.getEnvironment());
		return isSet(binder, "envoy.influxdb-migration-source.host") && isSet(binder, "envoy.influxdb-resource.token");
	}

	private boolean isSet(Binder binder, String name) {
		return StringUtils.hasLength(binder.bind(name, String.class).orElse(""));
	}
}
