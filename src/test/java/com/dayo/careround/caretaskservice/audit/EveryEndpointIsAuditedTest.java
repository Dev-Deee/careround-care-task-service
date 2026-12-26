package com.dayo.careround.caretaskservice.audit;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Answers.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/** A new endpoint fails here until somebody decides how it is audited, and names it in the right list. */
class EveryEndpointIsAuditedTest {

    // Opens the patient (or ward) through PatientAccess and records what it reads or changes.
    private static final Set<String> AUDITED = Set.of(
            "CareTaskController.list",
            "CareTaskController.create",
            "CareTaskController.medicationLog",
            "CareTaskController.getByPublicId",
            "CareTaskController.retract",
            "CareTaskController.claimOrStart",
            "CareTaskController.complete",
            "CareTaskController.cancel",
            "CareTaskController.refuse",
            "CareTaskController.move",
            "CareTaskController.orderMedicine",
            "CarePlanController.create",
            "CarePlanController.getByPublicId",
            "CarePlanController.deactivate",
            "MedicationDetailsController.attach",
            "MedicationDetailsController.getByCareTask");

    // Nothing about a patient, with the reason.
    private static final Set<String> EXEMPT = Set.of(
            "AuditController.list",
            "AuditController.missed",
            "AuditController.verify",
            "CareTaskController.stats",
            "CareProtocolController.create",
            "CareProtocolController.getAll",
            "TaskTypeDefinitionController.create",
            "TaskTypeDefinitionController.getAll");

    // These ask inside the service, where the patient is known; tested there.
    private static final Set<String> IN_THE_SERVICE = Set.of(
);

    /** Called with made-up arguments and nothing behind it, every other audited endpoint asks PatientAccess before anything else can happen. */
    @Test
    void everyAuditedEndpointAsksForAccess() throws Exception {
        for (String name : AUDITED) {
            if (IN_THE_SERVICE.contains(name)) continue;
            Class<?> controller = Class.forName("com.dayo.careround.caretaskservice.controllers." + name.substring(0, name.indexOf('.')));
            Method method = Arrays.stream(controller.getDeclaredMethods()).filter(m -> name.endsWith("." + m.getName())
                    && AnnotatedElementUtils.hasAnnotation(m, RequestMapping.class)).findFirst().orElseThrow();
            boolean[] asked = {false};
            var parameters = controller.getConstructors()[0].getParameterTypes();
            Object[] parts = Arrays.stream(parameters).map(type -> mock(type, call -> {
                String what = call.getMethod().getDeclaringClass().getSimpleName() + "." + call.getMethod().getName();
                if (what.matches("PatientAccess[.](open|openWard|readWard|openWithoutReason)|(RoundAccess|NoteService)[.](open|read)")) {
                    asked[0] = true;
                    throw new Asked();
                }
                if (call.getMethod().getReturnType() == boolean.class) return true; // in charge
                if (call.getMethod().getReturnType() == Map.class) return Map.of(UUID.randomUUID(), UUID.randomUUID());
                return RETURNS_DEFAULTS.answer(call);
            })).toArray();
            Object[] arguments = Arrays.stream(method.getParameterTypes())
                    .map(type -> type == List.class ? null : madeUp(type)).toArray(); // ids= excludes the other filters
            assertThatThrownBy(() -> method.invoke(controller.getConstructors()[0].newInstance(parts), arguments)).as(name).hasRootCauseInstanceOf(Asked.class);
            assertThat(asked[0]).as(name).isTrue();
        }
    }

    private static class Asked extends RuntimeException {}

    private static Object madeUp(Class<?> type) {
        if (type == UUID.class) return UUID.randomUUID();
        if (type == String.class) return "NURSE";
        if (type == boolean.class) return false;
        if (type == int.class) return 1;
        if (List.class.isAssignableFrom(type)) return List.of(UUID.randomUUID());
        if (!type.isRecord()) return null;
        try {
            var kinds = Arrays.stream(type.getRecordComponents()).map(c -> c.getType()).toArray(Class[]::new);
            return type.getDeclaredConstructor(kinds).newInstance(Arrays.stream(kinds).map(EveryEndpointIsAuditedTest::madeUp).toArray());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void everyEndpointIsInOneOfTheLists() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        Set<String> found = new TreeSet<>();
        for (var bean : scanner.findCandidateComponents("com.dayo.careround.caretaskservice")) {
            Class<?> controller = Class.forName(bean.getBeanClassName());
            if (controller.getProtectionDomain().getCodeSource().getLocation().getPath().contains("test-classes")) continue; // a stand-in of another test
            for (Method method : controller.getDeclaredMethods()) {
                if (AnnotatedElementUtils.hasAnnotation(method, RequestMapping.class)) found.add(controller.getSimpleName() + "." + method.getName());
            }
        }
        Set<String> listed = new TreeSet<>(AUDITED);
        listed.addAll(EXEMPT);
        assertThat(found).isEqualTo(listed);
    }
}
