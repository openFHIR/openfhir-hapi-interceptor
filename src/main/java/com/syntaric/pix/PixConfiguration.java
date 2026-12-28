package com.syntaric.pix;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import com.syntaric.InterceptorProperties;
import com.syntaric.PixManager;
import com.syntaric.openehr.OpenEhrCdrRegistry;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Selects the {@link PixManager} that {@code interceptor.pix.mode} names. */
@Configuration
@Slf4j
public class PixConfiguration {

    @Bean
    public PixManager pixManager(final InterceptorProperties interceptorProperties, final DaoRegistry daoRegistry,
                                 final OpenEhrCdrRegistry cdrRegistry, final FhirContext fhirContext) {
        final InterceptorProperties.Pix properties = interceptorProperties.getPix();
        final LocalPixManager local = new LocalPixManager(daoRegistry);
        if (properties.getMode() == InterceptorProperties.Pix.Mode.LOCAL) {
            return local;
        }

        if (StringUtils.isAnyBlank(properties.getBaseUrl(), properties.getPatientIdSystem())) {
            throw new IllegalStateException(
                    "interceptor.pix.mode=pixm needs interceptor.pix.base-url and interceptor.pix.patient-id-system");
        }
        if (properties.getReportedIdentifierSystems().isEmpty()) {
            log.warn("interceptor.pix.reported-identifier-systems is empty: nobody can find an EHR in the PIX "
                    + "manager by any identifier but this server's own patient id");
        }
        log.info("EHR IDs are kept in the PIX manager at {}", properties.getBaseUrl());
        return new PixmPixManager(new PixmClient(properties, fhirContext), local, cdrRegistry, properties);
    }
}
