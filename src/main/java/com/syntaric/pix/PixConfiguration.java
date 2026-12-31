package com.syntaric.pix;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import com.syntaric.InterceptorProperties;
import com.syntaric.PixManager;
import com.syntaric.openehr.OpenEhrCdrRegistry;
import com.syntaric.tenant.TenantChecks;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;
import java.util.Map;

/** Selects the {@link PixManager} that {@code interceptor.pix.mode} names. */
@Configuration
@Slf4j
public class PixConfiguration {

    @Bean
    public PixManager pixManager(final InterceptorProperties interceptorProperties, final DaoRegistry daoRegistry,
                                 final OpenEhrCdrRegistry cdrRegistry, final FhirContext fhirContext) {
        if (interceptorProperties.getTenants().isEmpty()) {
            return create(null, interceptorProperties.getPix(), daoRegistry, cdrRegistry, fhirContext);
        }
        TenantChecks.check(interceptorProperties, cdrRegistry.entries());
        final Map<String, PixManager> managers = new HashMap<>();
        interceptorProperties.getTenants().forEach((name, tenant) -> managers.put(name,
                create(name, interceptorProperties.getPix().with(tenant.getPix()), daoRegistry, cdrRegistry,
                        fhirContext)));
        return new TenantPixManager(interceptorProperties, managers);
    }

    private static PixManager create(final String tenant, final InterceptorProperties.Pix properties,
                                     final DaoRegistry daoRegistry, final OpenEhrCdrRegistry cdrRegistry,
                                     final FhirContext fhirContext) {
        final LocalPixManager local = new LocalPixManager(daoRegistry, tenant);
        if (properties.getMode() == InterceptorProperties.Pix.Mode.LOCAL) {
            return local;
        }

        if (StringUtils.isAnyBlank(properties.getBaseUrl(), properties.getPatientIdSystem())) {
            throw new IllegalStateException(
                    "interceptor.pix.mode=pixm needs interceptor.pix.base-url and interceptor.pix.patient-id-system");
        }
        final String ofTenant = tenant == null ? "" : " of tenant '" + tenant + "'";
        if (properties.getReportedIdentifierSystems().isEmpty()) {
            log.warn("interceptor.pix.reported-identifier-systems is empty{}: nobody can find an EHR in the PIX "
                    + "manager by any identifier but this server's own patient id", ofTenant);
        }
        log.info("EHR IDs{} are kept in the PIX manager at {}", ofTenant, properties.getBaseUrl());
        return new PixmPixManager(new PixmClient(properties, fhirContext), local, cdrRegistry, properties, tenant);
    }
}
