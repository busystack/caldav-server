package org.busystack.caldav.config;

import java.util.Set;
import org.busystack.dav.identity.IdentityConfiguration;
import org.busystack.dav.security.DavProfile;
import org.busystack.dav.security.session.BrowserSession;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** Domain wiring for the explicitly imported common identity and servlet services. */
@Configuration(proxyBeanMethods = false)
@Import(IdentityConfiguration.class)
public class CalDavIdentityConfiguration {
  @Bean
  DavProfile caldavProfile() {
    return new DavProfile(
        Set.of(
            "GET",
            "HEAD",
            "POST",
            "OPTIONS",
            "PUT",
            "DELETE",
            "PROPFIND",
            "PROPPATCH",
            "REPORT",
            "MKCALENDAR",
            "MKCOL",
            "COPY",
            "MOVE",
            "ACL"),
        Set.of("/.well-known/caldav"));
  }

  @Bean
  BrowserSession.LegacyProof legacyProof() {
    return value ->
        value instanceof org.busystack.caldav.security.session.BrowserSession.Proof prior
            ? new BrowserSession.Proof(
                prior.account(), prior.epoch(), prior.key(), prior.established(), prior.asserted())
            : null;
  }

  @Bean
  @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
  org.springframework.boot.web.servlet.FilterRegistrationBean<PortabilityWorkFilter>
      portabilityWork(org.busystack.caldav.management.PortabilityStorage storage) {
    var registration =
        new org.springframework.boot.web.servlet.FilterRegistrationBean<>(
            new PortabilityWorkFilter(storage));
    registration.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 2);
    return registration;
  }

  @Bean
  @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
  jakarta.servlet.MultipartConfigElement multipartConfig(
      org.busystack.caldav.management.PortabilityStorage storage) throws java.io.IOException {
    return new jakarta.servlet.MultipartConfigElement(
        storage.multipartDirectory().toString(),
        org.busystack.caldav.management.PortabilityStorage.FILE_BYTES,
        org.busystack.caldav.management.PortabilityStorage.UPLOAD_BYTES,
        0);
  }
}
