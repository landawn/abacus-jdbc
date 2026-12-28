/*
 * Copyright (c) 2019, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.landawn.abacus.jdbc;

import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.BeanNotOfRequiredTypeException;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;

import com.landawn.abacus.annotation.Internal;

/**
 * Lets {@link Jdbc.HandlerFactory} resolve {@link Jdbc.Handler} beans by name or type when creating a DAO proxy.
 * Register this bridge as a Spring bean in each application context that should provide handlers.
 *
 * <p>All bridge instances, including the one created by the framework, consult the most recently registered
 * context that has not been released. Bean lookup can still fail if the context has not finished refreshing
 * or closes during lookup. Registering the same context again keeps its original position. A close event
 * removes that context immediately. For example, closing a child context restores lookups in its parent if
 * both registered a bridge. If no close event arrives, destroying the last bridge also removes the context.</p>
 *
 * <p>A typical Spring configuration is</p>
 * <pre>{@code
 * @Configuration
 * public class JdbcConfig {
 *     @Bean
 *     public SpringApplicationContext springApplicationContext() {
 *         return new SpringApplicationContext();
 *     }
 * }
 * }</pre>
 *
 * @see org.springframework.context.ApplicationContext
 */
@Internal
public final class SpringApplicationContext implements ApplicationContextAware, ApplicationListener<ContextClosedEvent>, DisposableBean {

    // Jdbc.HandlerFactory constructs its own bridge outside Spring. Publish the newest context to every
    // instance without making lookups take the class monitor used by the lifecycle callbacks.
    private static final List<Registration> registeredContexts = new ArrayList<>(); // NOSONAR
    private static volatile ApplicationContext appContext; // NOSONAR

    // One shared registration per live context, with one reference per distinct bridge. Closing or clearing
    // invalidates the registration itself, so a late destroy() cannot release a newer use of the same context.
    private static final class Registration {
        private ApplicationContext context;
        private int bridges;

        Registration(final ApplicationContext context) {
            this.context = context;
        }
    }

    private Registration registration;

    /**
     * Registers the supplied context. Repeating the injection on the same bridge has no effect.
     * Moving a bridge to a different context releases its previous registration.
     *
     * <p>Spring calls this setter both as an {@link ApplicationContextAware} callback, when it initializes the bean, and
     * as an optional {@link Autowired} injection point, where annotation-driven injection is enabled; a bean that goes through
     * both registers its context once. Outside an {@code ApplicationContext} (a plain bean factory with annotation
     * processing), Spring has no context to inject and skips the setter: the bean is created and registers no context, so
     * lookups return {@code null} unless a context has been supplied to another instance.</p>
     *
     * <p>Passing {@code null} clears the process-wide holder, removing every registered context, after which
     * bean lookups return {@code null} until another context is supplied.</p>
     *
     * @param applicationContext the Spring application context, or {@code null} to clear the holder.
     */
    // ApplicationContextAware also works without annotation processing. Optional @Autowired covers
    // populate-only injection (autowireBean) and permits a plain bean factory with no ApplicationContext.
    @Autowired(required = false) // NOSONAR
    @Override
    public void setApplicationContext(final ApplicationContext applicationContext) {
        synchronized (SpringApplicationContext.class) {
            if (applicationContext == null) {
                for (final Registration current : registeredContexts) {
                    current.context = null;
                }
                registeredContexts.clear();
                registration = null;
            } else {
                if (registration != null && registration.context == applicationContext) {
                    return;
                }

                releaseRegistration();
                registration = findRegistration(applicationContext);
                if (registration == null) {
                    registration = new Registration(applicationContext);
                    registeredContexts.add(registration);
                }
                registration.bridges++;
            }

            updateCurrentContext();
        }
    }

    /**
     * Releases this bridge's registration, including after a failed refresh without a close event.
     * Other bridges remain registered. Repeated destruction has no effect.
     *
     * <p>If this bean's own creation fails after injection but before Spring registers its destruction
     * callback, a close event or explicit reset is still needed to remove the context.</p>
     */
    @Override
    public void destroy() {
        synchronized (SpringApplicationContext.class) {
            releaseRegistration();
            updateCurrentContext();
        }
    }

    /** Releases this bridge under the class monitor. The caller publishes the resulting context once. */
    private void releaseRegistration() {
        if (registration != null && registration.context != null && --registration.bridges == 0) {
            registeredContexts.remove(registration);
            registration.context = null;
        }
        registration = null;
    }

    /**
     * Removes the closed context from the holder; any other registered context (for example the parent of
     * a closed child context) remains available.
     *
     * @param event the context shutdown event.
     */
    @Override
    public void onApplicationEvent(final ContextClosedEvent event) {
        synchronized (SpringApplicationContext.class) {
            // Spring also publishes a child context's close event to its parent's listeners; removing
            // exactly the closed context keeps every other registered context, whoever receives it.
            final Registration closed = findRegistration(event.getApplicationContext());
            if (closed != null) {
                registeredContexts.remove(closed);
                closed.context = null;
                updateCurrentContext();
            }
        }
    }

    /** Finds a context by identity under the class monitor. */
    private static Registration findRegistration(final ApplicationContext context) {
        for (final Registration current : registeredContexts) {
            if (current.context == context) {
                return current;
            }
        }
        return null;
    }

    /** Publishes the most recently registered context to lookups. Must be called while holding the class monitor. */
    private static void updateCurrentContext() {
        appContext = registeredContexts.isEmpty() ? null : registeredContexts.getLast().context; // NOSONAR
    }

    /** Whether a failed lookup only means that the context has no such bean, rather than several candidates or one it cannot create. */
    static boolean isNoSuchBean(final Throwable failure) {
        return failure instanceof NoSuchBeanDefinitionException && !(failure instanceof NoUniqueBeanDefinitionException);
    }

    /** Fast-path check used internally to skip Spring lookup plumbing when no ApplicationContext is registered. */
    boolean hasApplicationContext() {
        return appContext != null;
    }

    /**
     * Constructs a new {@code SpringApplicationContext}.
     *
     * <p>The Spring {@link ApplicationContext} holder is populated by Spring after construction via
     * {@link #setApplicationContext(ApplicationContext)} ({@link ApplicationContextAware}), so calling
     * {@link #getBean(String)} or {@link #getBean(Class)} before Spring has supplied the context to any registered
     * instance will return {@code null}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Typically registered as a Spring @Bean; Spring then supplies the ApplicationContext through
     * // setApplicationContext(...), since the class implements ApplicationContextAware.
     * SpringApplicationContext ctx = new SpringApplicationContext();
     *
     * // Before Spring injects the ApplicationContext, lookups return null (no exception).
     * Object notReady = ctx.getBean("myDataSource"); // null until Spring finishes injection
     *
     * // After injection, beans are resolved by name or by type.
     * // DataSource ds = ctx.getBean(DataSource.class);
     * }</pre>
     *
     */
    public SpringApplicationContext() {
    }

    /**
     * Retrieves a bean from the Spring ApplicationContext by its name.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Object dataSource = springAppContext.getBean("myDataSource");
     * }</pre>
     *
     * <p>The lookup uses the most recently registered context that is still registered. Returns {@code null}
     * only when no context is registered: none has been injected yet, or every registered context has since
     * closed or had its bridge bean destroyed. If a context is registered but no bean with the given name
     * exists, {@code NoSuchBeanDefinitionException} is thrown.</p>
     *
     * @param name the name of the bean to retrieve.
     * @return the bean instance, or {@code null} if no ApplicationContext is registered (none injected yet, or all released after close/destruction).
     * @throws IllegalStateException if the supplied context has not been refreshed or has already been closed.
     * @throws IllegalArgumentException if the context is initialized and {@code name} is {@code null}.
     * @throws NoSuchBeanDefinitionException if no bean with the specified name is found.
     * @throws BeansException if the initialized context cannot create or retrieve the bean.
     * @see ApplicationContext#getBean(String)
     */
    public Object getBean(final String name) throws IllegalStateException, IllegalArgumentException, NoSuchBeanDefinitionException, BeansException {
        final ApplicationContext context = appContext;

        return context == null ? null : context.getBean(name);
    }

    /**
     * Retrieves a bean from the Spring ApplicationContext by its type.
     * This method returns a single bean of the specified type if exactly one exists in the context.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource dataSource = springAppContext.getBean(DataSource.class);
     * }</pre>
     *
     * @param <T> the bean type to be retrieved from the Spring context.
     * @param requiredType the class object representing the type of bean to retrieve.
     * @return the bean instance, or {@code null} if no ApplicationContext is registered (none injected yet, or all released after close/destruction).
     * @throws IllegalStateException if the supplied context has not been refreshed or has already been closed.
     * @throws IllegalArgumentException if the context is initialized and {@code requiredType} is {@code null}.
     * @throws NoSuchBeanDefinitionException if no bean of the given type exists.
     * @throws NoUniqueBeanDefinitionException if multiple candidates exist and none can be selected unambiguously.
     * @throws BeansException if the initialized context cannot create or retrieve the bean.
     * @see ApplicationContext#getBean(Class)
     */
    public <T> T getBean(final Class<T> requiredType)
            throws IllegalStateException, IllegalArgumentException, NoSuchBeanDefinitionException, NoUniqueBeanDefinitionException, BeansException {
        final ApplicationContext context = appContext;

        return context == null ? null : context.getBean(requiredType);
    }

    /**
     * Retrieves a bean from the Spring ApplicationContext by name, requiring it to be of the given type.
     *
     * <p>This is the typed counterpart of {@link #getBean(String)}: the bean is returned already cast to
     * {@code requiredType}, removing the need for a cast at the call site.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * DataSource dataSource = springAppContext.getBean("myDataSource", DataSource.class);
     * }</pre>
     *
     * @param <T> the bean type to be retrieved from the Spring context.
     * @param name the name of the bean to retrieve.
     * @param requiredType the class object representing the required type of the bean.
     * @return the bean instance, or {@code null} if no ApplicationContext is registered (none injected yet, or all released after close/destruction).
     * @throws IllegalStateException if the supplied context has not been refreshed or has already been closed.
     * @throws IllegalArgumentException if the context is initialized and {@code name} is {@code null}.
     * @throws NoSuchBeanDefinitionException if no bean with the specified name is found.
     * @throws BeanNotOfRequiredTypeException if the bean is not of the required type.
     * @throws BeansException if the initialized context cannot create or retrieve the bean.
     * @see ApplicationContext#getBean(String, Class)
     */
    public <T> T getBean(final String name, final Class<T> requiredType)
            throws IllegalStateException, IllegalArgumentException, NoSuchBeanDefinitionException, BeanNotOfRequiredTypeException, BeansException {
        final ApplicationContext context = appContext;

        return context == null ? null : context.getBean(name, requiredType);
    }
}
