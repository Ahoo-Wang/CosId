/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.cosid.spring.autoconfigure;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import me.ahoo.cosid.IdGenerator;
import me.ahoo.cosid.time.UuidV7Generator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.aot.AotDetector;
import org.springframework.aot.test.generate.TestGenerationContext;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.aot.ApplicationContextAotGenerator;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.SpringProperties;
import org.springframework.core.test.tools.CompileWithForkedClassLoader;
import org.springframework.core.test.tools.TestCompiler;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The generator beans in a context started from AOT-generated code (#1546): their types must be known from the bean
 * definitions alone.
 */
class CosIdGeneratorRegistrarAotTest {
    @AfterEach
    void aotOff() {
        SpringProperties.setProperty(AotDetector.AOT_ENABLED, null);
    }

    @Test
    @CompileWithForkedClassLoader
    void anEarlyLookupByTypeDoesNotStartTheRuntime() {
        GenericApplicationContext source = context();
        new AnnotatedBeanDefinitionReader(source).register(CosIdAutoConfiguration.class, EarlyLookup.class);
        TestGenerationContext generation = new TestGenerationContext();
        var initializer = new ApplicationContextAotGenerator().processAheadOfTime(source, generation);
        generation.writeGeneratedContent();

        TestCompiler.forSystem().with(generation).compile(compiled -> {
            SpringProperties.setProperty(AotDetector.AOT_ENABLED, "true");
            try (GenericApplicationContext context = context()) {
                initialize(compiled.getInstance(ApplicationContextInitializer.class, initializer.toString()), context);
                assertEquals(IdGenerator.class, context.getBeanFactory().getType("order", false));
                assertEquals(UuidV7Generator.class, context.getBeanFactory().getType("trace", false));

                context.refresh();

                assertTrue(context.getBean(Recorder.class).seen.contains(CosIdGeneratorRegistrar.RUNTIME_BEAN),
                    "the runtime was created before the bean post-processors were registered");
                assertTrue(context.getBean("order", IdGenerator.class).generate() > 0);
            }
        });
    }

    private static GenericApplicationContext context() {
        GenericApplicationContext context = new GenericApplicationContext();
        TestPropertyValues.of("cosid.namespace=app", "cosid.machine.static.slot=1", "cosid.generators.order.strategy=snowflake",
            "cosid.generators.trace.strategy=uuidv7").applyTo(context);
        return context;
    }

    @SuppressWarnings("unchecked")
    private static void initialize(ApplicationContextInitializer<?> initializer, GenericApplicationContext context) {
        ((ApplicationContextInitializer<GenericApplicationContext>) initializer).initialize(context);
    }

    /** What a post-processor asks for by type, as Spring Boot's meter registry post-processor does. */
    static final class Settings {
    }

    /** Keeps the names of the beans it processes. */
    static final class Recorder implements BeanPostProcessor {
        final Set<String> seen = ConcurrentHashMap.newKeySet();

        @Override
        public Object postProcessBeforeInitialization(Object bean, String beanName) {
            seen.add(beanName);
            return bean;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class EarlyLookup {
        @Bean
        static Settings settings() {
            return new Settings();
        }

        @Bean
        static Recorder recorder(Settings settings) {
            return new Recorder();
        }
    }
}
