package pl.aiwcorpo.mcp.platform.autoconfigure;

import java.util.List;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import pl.aiwcorpo.mcp.platform.auth.ReceiverMode;
import pl.aiwcorpo.mcp.platform.observability.ForeignToolPolicyCheck;
import pl.aiwcorpo.mcp.platform.server.ForeignPrimaryCustomizerCheck;

/**
 * Refuses to start when the beans that guard the server are not defined at all:
 * the configuration guard, the internal JWT verifier and filter, the audit post-processor, the policy engine and the resource checks, and the MCP server
 * customizer (without it the SDK validates the input itself, before the audit wrapper, and the audit and error
 * contracts do not hold). They are missing when
 * their auto-configurations are excluded, which {@code @SpringBootApplication(exclude = ...)} does without a property
 * that {@code PlatformDefaultsEnvironmentPostProcessor} could see. Registered through {@code spring.factories}
 * (an auto-configuration cannot check its own absence), so it works whatever the application excludes.
 *
 * <p>Applied in the {@code dev} profile too: there the guard is what keeps the relaxations on a loopback address,
 * so a server that excludes it would listen wherever {@code server.address} says. Not applied in a Spring test
 * context: a slice test (for example a web layer test of one controller) leaves the platform out on purpose, and
 * {@code DevProfileGuardAssertions#assertServerIsGuarded} checks the full application context of the server instead.
 */
public class PlatformPresenceCheck implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    /** Public for {@code DevProfileGuardAssertions}, which checks the same list in the server's own test context. */
    public static final List<String> REQUIRED_BEANS = List.of(ForeignToolPolicyCheck.CONFIGURATION_GUARD_BEAN,
            ForeignToolPolicyCheck.JWT_VERIFIER_BEAN, ForeignToolPolicyCheck.JWT_FILTER_BEAN,
            ForeignToolPolicyCheck.AUDIT_POST_PROCESSOR_BEAN, ForeignToolPolicyCheck.POLICY_ENGINE_BEAN,
            ForeignToolPolicyCheck.RESOURCE_POLICY_BEAN, ForeignPrimaryCustomizerCheck.STARTER_BEAN);

    /**
     * The beans a server in this environment must have: all of {@link #REQUIRED_BEANS}, except that an adapter ({@code receiver-mode:
     * adapter}) has no policies of the platform, so the auto-configuration that defines the policy engine and the resource checks is not
     * active and they are not required.
     */
    public static List<String> requiredBeans(Environment environment) {
        boolean withoutPolicies = Binder.get(environment).bind("aiwcorpo.mcp.platform.internal-jwt.receiver-mode", ReceiverMode.class)
                .map(mode -> mode != ReceiverMode.NATIVE).orElse(false);
        return withoutPolicies ? REQUIRED_BEANS.stream().filter(name -> !ForeignToolPolicyCheck.POLICY_ENGINE_BEAN.equals(name)
                && !ForeignToolPolicyCheck.RESOURCE_POLICY_BEAN.equals(name)).toList() : REQUIRED_BEANS;
    }

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        context.addBeanFactoryPostProcessor(new Check(context.getEnvironment()));
    }

    private record Check(Environment environment) implements BeanFactoryPostProcessor {

        @Override
        public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
            if (DevProfileEnvironment.inSpringTestContext()) {
                return;
            }
            List<String> missing = requiredBeans(environment).stream().filter(name -> !beanFactory.containsBeanDefinition(name)).toList();
            if (!missing.isEmpty()) {
                throw new IllegalStateException("The platform's beans " + missing + " are not defined: its "
                        + "auto-configurations are excluded (spring.autoconfigure.exclude or exclude on "
                        + "@SpringBootApplication). Without them the server runs without the configuration guard or "
                        + "the internal JWT check, and in the 'dev' profile that is a server on a developer machine that "
                        + "accepts anyone; remove the exclusion.");
            }
        }
    }
}
