package dev.getelements.elements.crossfire.service;

import dev.getelements.elements.crossfire.api.HostOrchestrationStrategy;
import dev.getelements.elements.crossfire.api.model.error.InvalidConfigurationException;
import dev.getelements.elements.sdk.Element;
import dev.getelements.elements.sdk.ElementRegistrySupplier;
import dev.getelements.elements.sdk.model.application.ElementServiceReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * Resolves the {@link HostOrchestrationStrategy} for a match from its configuration's
 * {@code hostOrchestration} {@link ElementServiceReference}.
 *
 * Shared by every call site that needs a strategy for a configured match (the signaling service
 * and the handshake handlers) so the resolve-by-reference dance lives in exactly one place — the
 * same caution recorded during the crossfire#3 review, which flagged the risk of duplicating
 * {@code V1HandshakeHandler.algorithmFromConfiguration()} a second time.
 */
public final class HostOrchestrationStrategies {

    private static final Logger logger = LoggerFactory.getLogger(HostOrchestrationStrategies.class);

    private HostOrchestrationStrategies() {
    }

    /**
     * Resolves the strategy: a null reference yields the default strategy; otherwise the named
     * Element is located in the registry, the service class is loaded from that Element's own
     * classloader, and the (optionally named) service instance is fetched from the Element's
     * service locator.
     *
     * @param requestingClass a class from the requesting Element, used to locate the registry
     * @param reference the configured reference, or null for the default
     * @param defaultStrategy the strategy to use when no reference is configured
     * @return the resolved strategy, never null
     * @throws dev.getelements.elements.crossfire.api.model.error.InvalidConfigurationException if the
     * referenced Element or its service cannot be resolved
     */
    public static HostOrchestrationStrategy resolve(
            final Class<?> requestingClass,
            final ElementServiceReference reference,
            final HostOrchestrationStrategy defaultStrategy) {

        if (reference == null) {
            return defaultStrategy;
        }

        final var element = findElement(requestingClass, reference.getElementName());

        final var type = resolveServiceType(element, reference);

        return reference.getServiceName() == null
                ? element.getServiceLocator().getInstance(type)
                : element.getServiceLocator().getInstance(type, reference.getServiceName());

    }

    private static Element findElement(final Class<?> requestingClass, final String elementName) {
        return ElementRegistrySupplier
                .getElementLocal(requestingClass)
                .get()
                .stream()
                .filter(e -> e.getElementRecord().definition().name().endsWith(elementName))
                .findFirst()
                .orElseThrow(() -> new InvalidConfigurationException(
                        "No element found with name: " + elementName));
    }

    private static Class<? extends HostOrchestrationStrategy> resolveServiceType(
            final Element element,
            final ElementServiceReference reference) {

        final var typeName = reference.getServiceType();

        if (typeName == null) {
            return HostOrchestrationStrategy.class;
        }

        try {

            final var type = element.getElementRecord().classLoader().loadClass(typeName);

            if (HostOrchestrationStrategy.class.isAssignableFrom(type)) {
                return (Class<? extends HostOrchestrationStrategy>) type;
            }

            logger.error("Host orchestration type {} is not assignable to HostOrchestrationStrategy. Using the interface instead.",
                    typeName);

        } catch (final ClassNotFoundException e) {
            logger.error("Unable to load host orchestration type {}. Using the interface instead.", typeName, e);
        }

        return HostOrchestrationStrategy.class;

    }

}
