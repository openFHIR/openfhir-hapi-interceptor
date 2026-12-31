package com.syntaric.tenant;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.interceptor.api.IInterceptorBroadcaster;
import ca.uhn.fhir.interceptor.executor.InterceptorService;
import ca.uhn.fhir.interceptor.model.ReadPartitionIdRequestDetails;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.api.dao.IFhirResourceDao;
import ca.uhn.fhir.jpa.entity.PartitionEntity;
import ca.uhn.fhir.jpa.model.config.PartitionSettings;
import ca.uhn.fhir.jpa.partition.IPartitionLookupSvc;
import ca.uhn.fhir.jpa.partition.RequestPartitionHelperSvc;
import ca.uhn.fhir.rest.api.server.RequestDetails;
import ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException;
import org.hl7.fhir.instance.model.api.IBaseResource;
import org.hl7.fhir.instance.model.api.IIdType;
import org.hl7.fhir.r4.model.Patient;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The Patients of a HAPI server with tenants. HAPI's own {@link RequestPartitionHelperSvc} decides which partition a
 * request is for, and refuses a request that names none.
 */
class PartitionedPatients {

    /** What HAPI calls for each update, also for one that the interceptor makes itself. */
    interface UpdateHook {
        void updated(Patient before, Patient after, RequestDetails request);
    }

    private final Map<String, Patient> patients = new TreeMap<>();
    private final RequestPartitionHelperSvc partitions = new RequestPartitionHelperSvc();
    private final List<String> partitionNames;
    UpdateHook updateHook = (before, after, request) -> { };

    PartitionedPatients(final FhirContext fhirContext, final String... partitionNames) {
        this.partitionNames = List.of(partitionNames);
        partitions.setPartitionSettings(new PartitionSettings().setPartitioningEnabled(true));
        ReflectionTestUtils.setField(partitions, "myFhirContext", fhirContext);
        ReflectionTestUtils.setField(partitions, "myInterceptorBroadcaster", new InterceptorService(),
                IInterceptorBroadcaster.class);
        ReflectionTestUtils.setField(partitions, "myPartitionConfigSvc", Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{IPartitionLookupSvc.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getPartitionByName")) {
                        return partition((String) args[0]);
                    }
                    throw new UnsupportedOperationException(method.getName());
                }));
    }

    /** As HAPI's own lookup: null for the default partition. */
    private PartitionEntity partition(final String name) {
        if (name.equals("DEFAULT")) {
            return null;
        }
        if (!partitionNames.contains(name)) {
            throw new IllegalArgumentException("unknown partition");
        }
        return new PartitionEntity().setName(name).setId(partitionNames.indexOf(name) + 1);
    }

    void put(final String tenant, final Patient patient) {
        patients.put(tenant + "/" + patient.getIdElement().getIdPart(), patient.copy());
    }

    void remove(final String tenant, final String patientId) {
        patients.remove(tenant + "/" + patientId);
    }

    Patient get(final String tenant, final String patientId) {
        return patients.get(tenant + "/" + patientId).copy();
    }

    @SuppressWarnings("unchecked")
    DaoRegistry daoRegistry(final FhirContext fhirContext) {
        final IFhirResourceDao<Patient> dao = (IFhirResourceDao<Patient>) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{IFhirResourceDao.class}, (proxy, method, args) ->
                        switch (method.getName()) {
                            case "read" -> read((IIdType) args[0], (RequestDetails) args[1]);
                            case "update" -> update((Patient) args[0], (RequestDetails) args[1]);
                            default -> throw new UnsupportedOperationException(method.getName());
                        });
        return new DaoRegistry(fhirContext) {
            @Override
            public <R extends IBaseResource> IFhirResourceDao<R> getResourceDao(final Class<R> type) {
                return (IFhirResourceDao<R>) dao;
            }
        };
    }

    private Patient read(final IIdType id, final RequestDetails request) {
        final String partition = partitions.determineReadPartitionForRequest(request,
                ReadPartitionIdRequestDetails.forRead("Patient", id, false)).getFirstPartitionNameOrNull();
        final Patient patient = patients.get(partition + "/" + id.getIdPart());
        if (patient == null) {
            throw new ResourceNotFoundException("no such patient in partition " + partition);
        }
        return patient.copy();
    }

    private Object update(final Patient after, final RequestDetails request) {
        final Patient before = read(after.getIdElement(), request);
        final String partition = partitions.determineCreatePartitionForRequest(request, after, "Patient")
                .getFirstPartitionNameOrNull();
        put(partition, after);
        updateHook.updated(before, after, request);
        return null;
    }
}
