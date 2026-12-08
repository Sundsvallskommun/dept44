package se.sundsvall.dept44.configuration;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.springdoc.webmvc.api.OpenApiWebMvcResource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.http.converter.yaml.JacksonYamlHttpMessageConverter;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.ContentNegotiationConfigurer;
import org.springframework.web.servlet.config.annotation.InterceptorRegistration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import se.sundsvall.dept44.problem.ThrowableProblem;
import se.sundsvall.dept44.requestid.RequestId;
import se.sundsvall.dept44.support.Identifier;
import se.sundsvall.dept44.support.Identifier.Type;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static se.sundsvall.dept44.configuration.Constants.APPLICATION_YAML;
import static se.sundsvall.dept44.configuration.Constants.APPLICATION_YML;

@ExtendWith(MockitoExtension.class)
class WebConfigurationTest {

	@Nested
	@SpringBootTest(classes = WebConfiguration.class, properties = "mdc.municipalityId.enabled=true")
	class WebConfigurationEnabledTest {

		@MockitoBean
		private OpenApiWebMvcResource mockOpenApiWebMvcResource;

		@Autowired
		private FilterRegistrationBean<WebConfiguration.RequestIdFilter> requestIdFilterRegistration;

		@Autowired
		private FilterRegistrationBean<WebConfiguration.DisableBrowserCacheFilter> disableBrowserCacheFilterRegistration;

		@Autowired
		private FilterRegistrationBean<WebConfiguration.MunicipalityIdFilter> municipalityIdFilterRegistration;

		@Autowired
		private WebConfiguration.IndexPageController indexPageController;

		@Autowired
		private WebConfiguration webConfiguration;

		@Test
		void requestIdFilterRegistrationIsAutowired() {
			assertThat(requestIdFilterRegistration).isNotNull();
		}

		@Test
		void disableBrowserCacheFilterRegistrationIsAutowired() {
			assertThat(disableBrowserCacheFilterRegistration).isNotNull();
		}

		@Test
		void municipalityIdFilterRegistrationIsAutowired() {
			assertThat(municipalityIdFilterRegistration).isNotNull();
		}

		@Test
		void indexPageControllerIsAutowired() {
			assertThat(indexPageController).isNotNull();
		}

		@Test
		void configureContentNegotiation() {
			final var contentNegotiationConfigurer = new ContentNegotiationConfigurer();
			webConfiguration.configureContentNegotiation(contentNegotiationConfigurer);

			assertThat(contentNegotiationConfigurer).isNotNull();
			assertThat(contentNegotiationConfigurer).extracting("mediaTypes")
				.asInstanceOf(InstanceOfAssertFactories.map(String.class, MediaType.class))
				.hasSize(8);
			assertThat(contentNegotiationConfigurer).extracting("factory").extracting("favorParameter").isEqualTo(false);
		}

		@Test
		void jacksonYamlHttpMessageConverter() {
			final var converter = WebConfiguration.jacksonYamlHttpMessageConverter();

			assertThat(converter.getSupportedMediaTypes()).containsExactly(APPLICATION_YAML, APPLICATION_YML);

			final var inclusion = converter.getMapper().serializationConfig().getDefaultPropertyInclusion();
			assertThat(inclusion.getValueInclusion()).isEqualTo(NON_NULL);
			assertThat(inclusion.getContentInclusion()).isEqualTo(NON_NULL);
		}

		@Test
		void yamlServerHttpMessageConvertersCustomizer() {
			final var builder = mock(HttpMessageConverters.ServerBuilder.class);
			final var captor = ArgumentCaptor.forClass(HttpMessageConverter.class);

			webConfiguration.yamlServerHttpMessageConvertersCustomizer().customize(builder);

			verify(builder).withYamlConverter(captor.capture());
			verifyNoMoreInteractions(builder);
			assertThat(captor.getValue()).isInstanceOf(JacksonYamlHttpMessageConverter.class);
			assertThat(captor.getValue().getSupportedMediaTypes()).containsExactly(APPLICATION_YAML, APPLICATION_YML);
		}

		@Test
		void addInterceptors() {
			final var interceptorRegistry = new InterceptorRegistry();
			webConfiguration.addInterceptors(interceptorRegistry);

			assertThat(interceptorRegistry).isNotNull();
			assertThat(interceptorRegistry).extracting("registrations").asInstanceOf(InstanceOfAssertFactories.list(InterceptorRegistration.class)).hasSize(1);
		}
	}

	@Nested
	@SpringBootTest(classes = WebConfiguration.class, properties = "openapi.enabled=false")
	class WebConfigurationWithIndexPageControllerDisabledTest {

		@MockitoBean
		private OpenApiWebMvcResource mockOpenApiWebMvcResource;

		@Autowired
		private FilterRegistrationBean<WebConfiguration.RequestIdFilter> requestIdFilterRegistration;

		@Autowired
		private FilterRegistrationBean<WebConfiguration.DisableBrowserCacheFilter> disableBrowserCacheFilterRegistration;

		@Autowired(required = false)
		private WebConfiguration.IndexPageController indexPageController;

		@Test
		void requestIdFilterRegistrationIsAutowired() {
			assertThat(requestIdFilterRegistration).isNotNull();
		}

		@Test
		void disableBrowserCacheFilterRegistrationIsAutowired() {
			assertThat(disableBrowserCacheFilterRegistration).isNotNull();
		}

		@Test
		void indexPageControllerIsNotAutowired() {
			assertThat(indexPageController).isNull();
		}
	}

	@Nested
	@SpringBootTest(classes = WebConfiguration.class, properties = "spring.main.web-application-type=reactive")
	class WebConfigurationDisabledTest {

		@MockitoBean
		private OpenApiWebMvcResource mockOpenApiWebMvcResource;

		@Autowired(required = false)
		private FilterRegistrationBean<WebConfiguration.RequestIdFilter> requestIdFilterRegistration;

		@Autowired(required = false)
		private FilterRegistrationBean<WebConfiguration.DisableBrowserCacheFilter> disableBrowserCacheFilterRegistration;

		@Autowired(required = false)
		private WebConfiguration.IndexPageController indexPageController;

		@Test
		void requestIdFilterRegistrationIsNotAutowired() {
			assertThat(requestIdFilterRegistration).isNull();
		}

		@Test
		void disableBrowserCacheFilterRegistrationIsNotAutowired() {
			assertThat(disableBrowserCacheFilterRegistration).isNull();
		}

		@Test
		void indexPageControllerIsNotAutowired() {
			assertThat(indexPageController).isNull();
		}
	}

	@Nested
	@SpringBootTest(classes = WebConfiguration.class)
	class IndexPageControllerTest {

		@Mock
		private HttpServletRequest httpServletRequestMock;

		@Mock
		private HttpServletResponse httpServletResponseMock;

		@MockitoBean
		private OpenApiWebMvcResource mockOpenApiWebMvcResource;

		@Autowired
		private WebConfiguration.IndexPageController indexPageController;

		@Test
		void showIndexPage() {
			assertThat(indexPageController.showIndexPage()).isNotNull();
		}

		@Test
		void getApiDocs() throws Exception {
			final var yamlBytes = "yamlString".getBytes();
			final var outputStream = new ByteArrayOutputStream();
			when(mockOpenApiWebMvcResource.openapiYaml(any(), anyString(), any())).thenReturn(yamlBytes);
			when(httpServletResponseMock.getOutputStream()).thenReturn(new ServletOutputStream() {
				@Override
				public void write(final int b) {
					outputStream.write(b);
				}

				@Override
				public void write(final byte[] b) throws IOException {
					outputStream.write(b);
				}

				@Override
				public boolean isReady() {
					return true;
				}

				@Override
				public void setWriteListener(final WriteListener listener) {
					// Not needed for test
				}
			});

			indexPageController.getApiDocs(httpServletRequestMock, httpServletResponseMock);

			verify(httpServletResponseMock).setContentType("application/yaml");
			assertThat(outputStream.toByteArray()).isEqualTo(yamlBytes);
		}
	}

	@Nested
	@SpringBootTest(classes = WebConfiguration.class)
	@ExtendWith(MockitoExtension.class)
	class RequestIdFilterTest {

		@MockitoBean
		private OpenApiWebMvcResource mockOpenApiWebMvcResource;

		@Mock
		private HttpServletRequest httpServletRequestMock;

		@Mock
		private HttpServletResponse httpServletResponseMock;

		@Mock
		private FilterChain filterChainMock;

		@Autowired
		private FilterRegistrationBean<WebConfiguration.RequestIdFilter> requestIdFilterRegistration;

		@Test
		void doFilterInternal() throws IOException, ServletException {
			final var requestId = "requestId";
			final var requestIdFilter = requestIdFilterRegistration.getFilter();

			when(httpServletRequestMock.getHeader(anyString())).thenReturn(requestId);
			doNothing().when(filterChainMock).doFilter(httpServletRequestMock, httpServletResponseMock);

			requestIdFilter.doFilterInternal(httpServletRequestMock, httpServletResponseMock, filterChainMock);

			verify(filterChainMock).doFilter(httpServletRequestMock, httpServletResponseMock);
			verify(httpServletRequestMock).getHeader(RequestId.HEADER_NAME);
		}
	}

	@Nested
	@SpringBootTest(classes = WebConfiguration.class)
	class IdentifierFilterTest {

		@MockitoBean
		private OpenApiWebMvcResource mockOpenApiWebMvcResource;

		@Mock
		private HttpServletRequest httpServletRequestMock;

		@Mock
		private HttpServletResponse httpServletResponseMock;

		@Mock
		private FilterChain filterChainMock;

		@Autowired
		private FilterRegistrationBean<WebConfiguration.IdentifierFilter> identifierFilterRegistration;

		static Stream<Arguments> argumentsProvider() {
			return Stream.of(
				Arguments.of("X-Sent-By", "joe01doe; type=adAccount", Identifier.create().withType(Type.AD_ACCOUNT).withTypeString("AD_ACCOUNT").withValue("joe01doe")),
				Arguments.of("X-Sent-By", "fc956c60-d6ea-4ce6-9d9c-d71f8ab91be9; type=partyId", Identifier.create().withType(Type.PARTY_ID).withTypeString("PARTY_ID").withValue("fc956c60-d6ea-4ce6-9d9c-d71f8ab91be9")),
				Arguments.of("X-Sent-By", "xyz123; type=customType", Identifier.create().withType(Type.CUSTOM).withTypeString("customType").withValue("xyz123")),
				Arguments.of("X-Sent-By", null, null));
		}

		@ParameterizedTest
		@MethodSource("argumentsProvider")
		void doFilterInternal(final String headerName, final String headerValue, final Identifier expected) throws IOException, ServletException {
			// Arrange
			final var identifierFilter = identifierFilterRegistration.getFilter();

			when(httpServletRequestMock.getHeader(headerName)).thenReturn(headerValue);

			// Capture the MDC content as seen by the downstream filter chain.
			final var sentByDuringChain = new String[2];
			doAnswer(_ -> {
				sentByDuringChain[0] = MDC.get(Identifier.MDC_SENT_BY_KEY);
				sentByDuringChain[1] = MDC.get(Identifier.MDC_SENT_BY_TYPE_KEY);
				return null;
			}).when(filterChainMock).doFilter(httpServletRequestMock, httpServletResponseMock);

			assertThat(Identifier.get()).isNull();

			// Act
			identifierFilter.doFilterInternal(httpServletRequestMock, httpServletResponseMock, filterChainMock);

			// Assert - MDC is populated during the chain and cleared afterwards
			if (expected != null) {
				assertThat(sentByDuringChain[0]).isEqualTo(expected.getValue());
				assertThat(sentByDuringChain[1]).isNotNull();
			} else {
				assertThat(sentByDuringChain[0]).isNull();
				assertThat(sentByDuringChain[1]).isNull();
			}
			assertThat(Identifier.get()).isNull();
			assertThat(MDC.get(Identifier.MDC_SENT_BY_KEY)).isNull();
			assertThat(MDC.get(Identifier.MDC_SENT_BY_TYPE_KEY)).isNull();
			verify(filterChainMock).doFilter(httpServletRequestMock, httpServletResponseMock);
			verify(httpServletRequestMock).getHeader(headerName);
			verifyNoMoreInteractions(httpServletRequestMock);
		}
	}

	@Nested
	@SpringBootTest(classes = WebConfiguration.class)
	class DisableBrowserCacheFilterTest {

		@MockitoBean
		private OpenApiWebMvcResource mockOpenApiWebMvcResource;

		@Mock
		private HttpServletRequest httpServletRequestMock;

		@Mock
		private HttpServletResponse httpServletResponseMock;

		@Mock
		private FilterChain filterChainMock;

		@Autowired
		private FilterRegistrationBean<WebConfiguration.DisableBrowserCacheFilter> disableBrowserCacheFilterRegistration;

		@Test
		void doFilterInternal() throws IOException, ServletException {
			final var disableBrowserCacheFilter = disableBrowserCacheFilterRegistration.getFilter();

			doNothing().when(filterChainMock).doFilter(httpServletRequestMock, httpServletResponseMock);

			disableBrowserCacheFilter.doFilterInternal(httpServletRequestMock, httpServletResponseMock, filterChainMock);

			verify(filterChainMock).doFilter(httpServletRequestMock, httpServletResponseMock);
			verify(httpServletResponseMock).setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
			verify(httpServletResponseMock).setIntHeader(HttpHeaders.EXPIRES, 0);
			verify(httpServletResponseMock).setHeader(HttpHeaders.PRAGMA, "no-cache");
			verifyNoMoreInteractions(filterChainMock, httpServletResponseMock);
		}
	}

	@Nested
	@SpringBootTest(classes = WebConfiguration.class, properties = {
		"mdc.municipalityId.enabled=true"
	})
	class MunicipalityIdFilterTest {

		@MockitoBean
		private OpenApiWebMvcResource mockOpenApiWebMvcResource;

		@Mock
		private HttpServletRequest httpServletRequestMock;

		@Mock
		private HttpServletResponse httpServletResponseMock;

		@Mock
		private FilterChain filterChainMock;

		@Autowired
		private FilterRegistrationBean<WebConfiguration.MunicipalityIdFilter> municipalityIdFilterRegistration;

		@Test
		void doFilterInternal() throws IOException, ServletException {

			final var municipalityIdFilter = municipalityIdFilterRegistration.getFilter();
			final var uri = "/2281/somepath/123";

			when(httpServletRequestMock.getRequestURI()).thenReturn(uri);
			doNothing().when(filterChainMock).doFilter(httpServletRequestMock, httpServletResponseMock);

			try (final MockedStatic<MDC> mdc = Mockito.mockStatic(MDC.class)) {
				municipalityIdFilter.doFilterInternal(httpServletRequestMock, httpServletResponseMock, filterChainMock);
				mdc.verify(() -> MDC.put("municipalityId", "2281"));
				mdc.verify(() -> MDC.remove("municipalityId"));
			}

			verify(filterChainMock).doFilter(httpServletRequestMock, httpServletResponseMock);
			verify(httpServletRequestMock).getRequestURI();
		}
	}

	@Nested
	@SpringBootTest(classes = WebConfiguration.class)
	class MunicipalityIdInterceptorTest {

		@MockitoBean
		private OpenApiWebMvcResource mockOpenApiWebMvcResource;

		@Mock
		private HttpServletRequest httpServletRequestMock;

		@Mock
		private HttpServletResponse httpServletResponseMock;

		private WebConfiguration.MunicipalityIdInterceptor municipalityIdInterceptor;

		@ParameterizedTest
		@ValueSource(strings = {
			"2281", "2260"
		})
		void preHandleWithAllowedIds(final String municipalityId) {
			final var object = new Object();
			municipalityIdInterceptor = new WebConfiguration.MunicipalityIdInterceptor(List.of(municipalityId));

			when(httpServletRequestMock.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE)).thenReturn(Map.of("municipalityId", municipalityId));

			assertThat(municipalityIdInterceptor.preHandle(httpServletRequestMock, httpServletResponseMock, object)).isTrue();
		}

		@ParameterizedTest
		@ValueSource(strings = {
			"2281", "2260"
		})
		void preHandleWithNotAllowedIds(final String municipalityId) {
			final var object = new Object();
			municipalityIdInterceptor = new WebConfiguration.MunicipalityIdInterceptor(List.of("1234", "3214"));

			when(httpServletRequestMock.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE)).thenReturn(Map.of("municipalityId", municipalityId));

			assertThatThrownBy(() -> municipalityIdInterceptor.preHandle(httpServletRequestMock, httpServletResponseMock, object))
				.isInstanceOf(ThrowableProblem.class)
				.hasMessage("Not implemented for municipalityId: " + municipalityId);
		}

		@Test
		void preHandleLetsThroughRequestsWithoutAMunicipalityVariable() {
			final var object = new Object();
			municipalityIdInterceptor = new WebConfiguration.MunicipalityIdInterceptor(List.of("2281"));

			// E.g. /api-docs: no path variables at all
			assertThat(municipalityIdInterceptor.preHandle(httpServletRequestMock, httpServletResponseMock, object)).isTrue();

			// E.g. /status/{id}: other path variables only
			when(httpServletRequestMock.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE)).thenReturn(Map.of("id", "1"));
			assertThat(municipalityIdInterceptor.preHandle(httpServletRequestMock, httpServletResponseMock, object)).isTrue();
		}

		@Test
		void preHandleWithNoConfiguredMunicipalityIds() {
			final var object = new Object();
			municipalityIdInterceptor = new WebConfiguration.MunicipalityIdInterceptor(List.of());

			assertThat(municipalityIdInterceptor.preHandle(httpServletRequestMock, httpServletResponseMock, object)).isTrue();
		}
	}
}
