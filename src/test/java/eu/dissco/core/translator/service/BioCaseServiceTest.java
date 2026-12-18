package eu.dissco.core.translator.service;

import static eu.dissco.core.translator.TestUtils.MAPPER;
import static eu.dissco.core.translator.TestUtils.NORMALISED_PHYSICAL_SPECIMEN_ID;
import static eu.dissco.core.translator.TestUtils.ORGANISATION_ID;
import static eu.dissco.core.translator.TestUtils.givenDigitalMedia;
import static eu.dissco.core.translator.TestUtils.givenDigitalSpecimen;
import static eu.dissco.core.translator.TestUtils.givenReport;
import static eu.dissco.core.translator.TestUtils.loadResourceFile;
import static java.util.Collections.emptyMap;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.times;

import eu.dissco.core.translator.component.SourceSystemComponent;
import eu.dissco.core.translator.database.jooq.enums.JobState;
import eu.dissco.core.translator.domain.DigitalSpecimenEvent;
import eu.dissco.core.translator.domain.TranslatorJobReport;
import eu.dissco.core.translator.domain.TranslatorJobResult;
import eu.dissco.core.translator.properties.ApplicationProperties;
import eu.dissco.core.translator.properties.FdoProperties;
import eu.dissco.core.translator.properties.MasProperties;
import eu.dissco.core.translator.schema.DigitalMedia;
import eu.dissco.core.translator.schema.DigitalSpecimen;
import eu.dissco.core.translator.terms.BaseDigitalObjectDirector;
import freemarker.cache.FileTemplateLoader;
import freemarker.template.Configuration;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import javax.xml.stream.XMLInputFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClient.RequestHeadersSpec;
import org.springframework.web.reactive.function.client.WebClient.RequestHeadersUriSpec;
import org.springframework.web.reactive.function.client.WebClient.ResponseSpec;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

@ExtendWith(MockitoExtension.class)
class BioCaseServiceTest {

  private final XMLInputFactory factory = XMLInputFactory.newFactory();
  private final ApplicationProperties properties = new ApplicationProperties();
  @Mock
  private WebClient webClient;
  @Mock
  private SourceSystemComponent sourceSystemComponent;
  @Mock
  private RequestHeadersUriSpec headersSpec;
  @Mock
  private RequestHeadersSpec uriSpec;
  @Mock
  private ResponseSpec responseSpec;
  @Mock
  private RabbitMqService rabbitMqService;
  @Mock
  private MasProperties masProperties;
  @Mock
  private BaseDigitalObjectDirector digitalSpecimenDirector;
  @Mock
  private FdoProperties fdoProperties;
  private BioCaseService service;

  @BeforeEach
  void setup() throws IOException {
    var configuration = new Configuration(Configuration.VERSION_2_3_31);
    configuration.setTemplateLoader(
        new FileTemplateLoader(new ClassPathResource("templates").getFile()));
    service = new BioCaseService(MAPPER, properties, webClient, sourceSystemComponent,
        configuration, factory,
        rabbitMqService, masProperties, digitalSpecimenDirector, fdoProperties);

    // Given
    givenJsonWebclient();
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 50, 99})
  @NullSource
  void testRetrieveData206(Integer processedRecords) throws Exception {
    // Given
    properties.setMaxItems(processedRecords);
    if (processedRecords == null) {
      processedRecords = 100;
    }
    var expectedResult = new TranslatorJobResult(JobState.COMPLETED, givenReport(processedRecords));
    given(sourceSystemComponent.getSourceSystemEndpoint()).willReturn("https://endpoint.com");
    given(responseSpec.bodyToMono(any(Class.class))).willReturn(
            Mono.just(loadResourceFile("biocase/geocase-record-dropped.xml")))
        .willReturn(Mono.just(loadResourceFile("biocase/biocase-206-response.xml")));
    given(fdoProperties.getDigitalSpecimenType()).willReturn("Doi of the digital specimen");
    given(digitalSpecimenDirector.assembleDigitalSpecimenTerm(any(JsonNode.class), anyBoolean()))
        .willReturn(givenDigitalSpecimen());

    // When
    var result = service.retrieveData();

    // Then
    assertThat(result).isEqualTo(expectedResult);
    if (processedRecords >= 99) {
      then(webClient).should(times(2)).get();
    } else {
      then(webClient).should(times(1)).get();
    }
    then(rabbitMqService).should(times(processedRecords)).sendMessage(any(
        DigitalSpecimenEvent.class));
  }

  @Test
  void testRetrieveDataWithMedia206() throws Exception {
    // Given
    var expectedResult = new TranslatorJobResult(JobState.COMPLETED, givenReport(100, 100));
    given(sourceSystemComponent.getSourceSystemEndpoint()).willReturn("https://endpoint.com");
    given(responseSpec.bodyToMono(any(Class.class))).willReturn(
        Mono.just(loadResourceFile("biocase/biocase-206-with-media.xml")));
    properties.setItemsPerRequest(101);
    given(digitalSpecimenDirector.assembleDigitalSpecimenTerm(any(JsonNode.class), anyBoolean()))
        .willReturn(givenDigitalSpecimen());
    given(fdoProperties.getDigitalSpecimenType()).willReturn("Doi of the digital specimen");
    given(fdoProperties.getDigitalMediaType()).willReturn("Doi of the digital media");
    given(digitalSpecimenDirector.assembleDigitalMedia(anyBoolean(), any(JsonNode.class),
        anyString()))
        .willReturn(givenDigitalMedia());

    // When
    var result = service.retrieveData();

    // Then
    assertThat(result).isEqualTo(expectedResult);
    then(webClient).should(times(1)).get();
    then(rabbitMqService).should(times(100)).sendMessage(any(
        DigitalSpecimenEvent.class));
  }

  @Test
  void testRetrieveDataMediaWithRestrictedLicense() throws Exception {
    // Given
    var expectedResult = new TranslatorJobResult(JobState.COMPLETED,
        new TranslatorJobReport(new HashMap<>(), Map.of(), 1, 1,0, 0));
    var bySaMedia = new DigitalMedia()
        .withDctermsRights("https://creativecommons.org/licenses/by-sa/3.0/")
        .withAcAccessURI("https://accessuri.eu/image_1");
    given(sourceSystemComponent.getSourceSystemEndpoint()).willReturn("https://endpoint.com");
    given(responseSpec.bodyToMono(any(Class.class))).willReturn(
        Mono.just(loadResourceFile("biocase/biocase-206-with-by-sa-media.xml")));
    properties.setItemsPerRequest(101);
    given(digitalSpecimenDirector.assembleDigitalSpecimenTerm(any(JsonNode.class), anyBoolean()))
        .willReturn(givenDigitalSpecimen());
    given(fdoProperties.getDigitalSpecimenType()).willReturn("Doi of the digital specimen");
    given(fdoProperties.getDigitalMediaType()).willReturn("Doi of the digital media");
    given(digitalSpecimenDirector.assembleDigitalMedia(anyBoolean(), any(JsonNode.class),
        anyString())).willReturn(bySaMedia);

    // When
    var result = service.retrieveData();

    // Then
    assertThat(result).isEqualTo(expectedResult);
    var captor = ArgumentCaptor.forClass(DigitalSpecimenEvent.class);
    then(webClient).should(times(1)).get();
    then(rabbitMqService).should(times(1)).sendMessage(captor.capture());
    assertThat(captor.getValue().digitalMediaEvents()).hasSize(1);
    assertThat(captor.getValue().digitalMediaEvents().getFirst().digitalMedia().attributes())
        .isEqualTo(bySaMedia);
  }

  @Test
  void testRetrieveDataMediaWithoutAccessUri() throws Exception {
    // Given
    var expectedResult = new TranslatorJobResult(JobState.COMPLETED,
        new TranslatorJobReport(emptyMap(), Map.of("Missing Access URI", 2), 1, 0, 0, 2));
    given(sourceSystemComponent.getSourceSystemEndpoint()).willReturn("https://endpoint.com");
    given(responseSpec.bodyToMono(any(Class.class))).willReturn(
        Mono.just(loadResourceFile("biocase/biocase-206-with-empty-access-uri.xml")));
    properties.setItemsPerRequest(101);
    given(digitalSpecimenDirector.assembleDigitalSpecimenTerm(any(JsonNode.class), anyBoolean()))
        .willReturn(givenDigitalSpecimen());
    given(fdoProperties.getDigitalSpecimenType()).willReturn("Doi of the digital specimen");
    given(digitalSpecimenDirector.assembleDigitalMedia(anyBoolean(), any(JsonNode.class),
        anyString())).willReturn(new DigitalMedia());

    // When
    var result = service.retrieveData();

    // Then
    assertThat(result).isEqualTo(expectedResult);
    var captor = ArgumentCaptor.forClass(DigitalSpecimenEvent.class);
    then(rabbitMqService).should(times(1)).sendMessage(captor.capture());
    assertThat(captor.getValue().digitalMediaEvents()).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("provideInvalidDigitalSpecimen")
  void testRetrieveDataInvalidSpecimen(DigitalSpecimen digitalSpecimen, TranslatorJobReport report) throws Exception {
    // Given
    var expectedResult = new TranslatorJobResult(JobState.COMPLETED, report);
    given(sourceSystemComponent.getSourceSystemEndpoint()).willReturn("https://endpoint.com");
    given(responseSpec.bodyToMono(any(Class.class))).willReturn(
        Mono.just(loadResourceFile("biocase/biocase-206-with-media.xml")));
    properties.setItemsPerRequest(101);
    given(digitalSpecimenDirector.assembleDigitalSpecimenTerm(any(JsonNode.class), anyBoolean()))
        .willReturn(digitalSpecimen);

    // When
    var result = service.retrieveData();

    // Then
    assertThat(result).isEqualTo(expectedResult);
    then(webClient).should(times(1)).get();
    then(rabbitMqService).shouldHaveNoInteractions();
  }

  private static Stream<Arguments> provideInvalidDigitalSpecimen() {
    return Stream.of(
        Arguments.of(new DigitalSpecimen().withOdsNormalisedPhysicalSpecimenID(
                NORMALISED_PHYSICAL_SPECIMEN_ID),
            new TranslatorJobReport(Map.of("Missing Organisation ID", 100), emptyMap(), 0, 0, 100, 0)),
        Arguments.of(new DigitalSpecimen().withOdsOrganisationID(ORGANISATION_ID),
            new TranslatorJobReport(Map.of("Missing Normalised Physical Specimen Identifier", 100),
                emptyMap(), 0, 0, 100, 0))
    );
  }

  private void givenJsonWebclient() {
    given(webClient.get()).willReturn(headersSpec);
    given(headersSpec.uri(anyString())).willReturn(uriSpec);
    given(uriSpec.retrieve()).willReturn(responseSpec);
  }


}
