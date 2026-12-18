package eu.dissco.core.translator.service;

import eu.dissco.core.translator.Profiles;
import eu.dissco.core.translator.component.SourceSystemComponent;
import eu.dissco.core.translator.database.jooq.enums.JobState;
import eu.dissco.core.translator.domain.DigitalMediaEvent;
import eu.dissco.core.translator.domain.DigitalMediaWrapper;
import eu.dissco.core.translator.domain.DigitalSpecimenEvent;
import eu.dissco.core.translator.domain.DigitalSpecimenWrapper;
import eu.dissco.core.translator.domain.TranslatorJobReport;
import eu.dissco.core.translator.domain.TranslatorJobResult;
import eu.dissco.core.translator.exception.DiSSCoDataException;
import eu.dissco.core.translator.exception.DisscoRepositoryException;
import eu.dissco.core.translator.exception.OrganisationException;
import eu.dissco.core.translator.exception.ReachedMaximumLimitException;
import eu.dissco.core.translator.properties.ApplicationProperties;
import eu.dissco.core.translator.properties.DwcaProperties;
import eu.dissco.core.translator.properties.FdoProperties;
import eu.dissco.core.translator.properties.MasProperties;
import eu.dissco.core.translator.repository.DwcaRepository;
import eu.dissco.core.translator.terms.BaseDigitalObjectDirector;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import javax.xml.namespace.QName;
import javax.xml.stream.XMLEventReader;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.tuple.Pair;
import org.gbif.dwc.Archive;
import org.gbif.dwc.ArchiveFile;
import org.gbif.dwc.DwcFiles;
import org.gbif.dwc.record.Record;
import org.gbif.dwc.terms.DwcaTerm;
import org.gbif.dwc.terms.Term;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
@Slf4j
@Profile(Profiles.DWCA)
public class DwcaService extends AbstractDataRetrievalService {

  public static final String GBIF_MULTIMEDIA = "gbif:Multimedia";
  public static final String AC_MULTIMEDIA = "ac:Multimedia";
  public static final String EXTENSIONS = "extensions";
  private static final String DWC_ASSOCIATED_MEDIA = "dwc:associatedMedia";
  private static final String EML_LICENSE = "eml:license";

  private final JsonMapper mapper;
  private final WebClient webClient;
  private final DwcaProperties dwcaProperties;
  private final RabbitMqService rabbitMqService;
  private final MasProperties masProperties;
  private final SourceSystemComponent sourceSystemComponent;
  private final DwcaRepository dwcaRepository;
  private final BaseDigitalObjectDirector digitalSpecimenDirector;
  private final FdoProperties fdoProperties;
  private final ApplicationProperties applicationProperties;
  private final XMLInputFactory xmlFactory;

  public DwcaService(JsonMapper mapper, WebClient webClient,
      DwcaProperties dwcaProperties, RabbitMqService rabbitMqService, MasProperties masProperties,
      SourceSystemComponent sourceSystemComponent, DwcaRepository dwcaRepository,
      BaseDigitalObjectDirector digitalSpecimenDirector, FdoProperties fdoProperties,
      ApplicationProperties applicationProperties, XMLInputFactory xmlFactory) {
    super(new TranslatorJobReport());
    this.mapper = mapper;
    this.webClient = webClient;
    this.dwcaProperties = dwcaProperties;
    this.rabbitMqService = rabbitMqService;
    this.masProperties = masProperties;
    this.sourceSystemComponent = sourceSystemComponent;
    this.dwcaRepository = dwcaRepository;
    this.digitalSpecimenDirector = digitalSpecimenDirector;
    this.fdoProperties = fdoProperties;
    this.applicationProperties = applicationProperties;
    this.xmlFactory = xmlFactory;
  }

  @Override
  public TranslatorJobResult retrieveData() {
    var endpoint = sourceSystemComponent.getSourceSystemEndpoint();
    Archive archive = null;
    try {
      var file = Path.of(dwcaProperties.getDownloadFile());
      var buffer = webClient.get().uri(URI.create(endpoint)).retrieve()
          .bodyToFlux(DataBuffer.class);
      DataBufferUtils.write(buffer, Files.newOutputStream(file)).map(DataBufferUtils::release)
          .then().toFuture().get();
      archive = DwcFiles.fromCompressed(file, Path.of(dwcaProperties.getTempFolder()));
      var ids = postArchiveToDatabase(archive);
      getSpecimenData(ids, archive);
    } catch (IOException e) {
      log.error("Failed to open output stream for download file", e);
      return new TranslatorJobResult(JobState.FAILED, report);
    } catch (ExecutionException e) {
      log.error("Failed during downloading file with exception", e.getCause());
      return new TranslatorJobResult(JobState.FAILED, report);
    } catch (InterruptedException e) {
      log.error("Failed during downloading file due to interruption", e);
      Thread.currentThread().interrupt();
      return new TranslatorJobResult(JobState.FAILED, report);
    } catch (DisscoRepositoryException e) {
      log.error("Failed during batch copy into temp tables with exception", e);
      return new TranslatorJobResult(JobState.FAILED, report);
    } finally {
      if (archive != null) {
        log.info("Cleaning up database tables");
        removeTempTables(archive);
      }
    }
    return new TranslatorJobResult(JobState.COMPLETED, report);
  }

  public void getSpecimenData(Set<String> ids, Archive archive)
      throws IOException {
    var batches = prepareChunks(ids, 10000);
    sourceSystemComponent.storeEmlRecord(archive.getMetadataLocationFile());
    var optionalEmlData = addDatasetMeta(archive.getMetadataLocationFile());
    try {
      for (var batch : batches) {
        log.info("Starting to get records for: core");
        var specimenData = dwcaRepository.getCoreRecords(batch,
            getTableName(archive.getCore(), true));
        log.info("Got specimen batch: {}", batch.size());
        addExtensionsToSpecimen(archive, batch, specimenData);
        log.info("Start translation and publishing of batch: {}", specimenData.size());
        processDigitalSpecimen(specimenData.values(), optionalEmlData);
      }
    } catch (ReachedMaximumLimitException _) {
      log.warn("Reached maximum limit of {} processed specimens out of {} specimens available",
          applicationProperties.getMaxItems(), ids.size());
      return;
    }
    log.info("Finished processing all {} specimens available", ids.size());
  }

  private void addExtensionsToSpecimen(Archive archive, List<String> batch,
      Map<String, ObjectNode> specimenData) {
    for (var extension : archive.getExtensions()) {
      log.info("Starting to get records for: {} ", getTableName(extension, false));
      var extensionData = dwcaRepository.getRecords(batch, getTableName(extension, false));
      log.info("Got {} with records: {} ", getTableName(extension, false), extensionData.size());
      for (var specimenValue : specimenData.entrySet()) {
        var extensionValue = extensionData.get(specimenValue.getKey());
        if (extensionValue != null && specimenValue.getValue() != null) {
          var jsonArrayNode = mapper.createArrayNode();
          for (var recordValue : extensionValue) {
            jsonArrayNode.add(recordValue);
          }
          var extensionArray = (ObjectNode) specimenValue.getValue().get(EXTENSIONS);
          extensionArray.set(extension.getRowType().prefixedName(), jsonArrayNode);
        }
      }
    }
  }

  private void processDigitalSpecimen(Collection<ObjectNode> fullRecords,
      Optional<Map<String, String>> optionalEmlData)
      throws ReachedMaximumLimitException {
    for (var fullRecord : fullRecords) {
      if (fullRecord != null) {
        if (applicationProperties.getMaxItems() != null
            && report.getSuccessfulSpecimen() >= applicationProperties.getMaxItems()) {
          throw new ReachedMaximumLimitException();
        }
        try {
          optionalEmlData.ifPresent(emlData -> addEmlDataToRecord(fullRecord, emlData));
          var digitalObjects = createDigitalObjects(fullRecord);
          log.debug("Digital Specimen: {}", digitalObjects);
          var translatorEvent = new DigitalSpecimenEvent(
              masProperties.getSpecimenMass(),
              digitalObjects.getLeft(),
              digitalObjects.getRight(),
              masProperties.getForceMasSchedule());
          rabbitMqService.sendMessage(translatorEvent);
          report.incrementSuccessfulRecords(digitalObjects.getRight().size());
        } catch (DiSSCoDataException _) {
          log.warn("Encountered data issue with record: {}", fullRecord);
        }
      }
    }
  }

  private void retrieveTitle(XMLEventReader xmlEventReader, HashMap<String, String> emlData)
      throws XMLStreamException {
    var title = xmlEventReader.nextEvent().asCharacters().getData();
    if (title != null) {
      log.debug("Found the dataset title in eml: {}", title);
      emlData.put("eml:title", title);
    }
  }

  private void addEmlDataToRecord(ObjectNode fullRecord, Map<String, String> emlData) {
    for (var entry : emlData.entrySet()) {
      fullRecord.put(entry.getKey(), entry.getValue());
    }
  }

  private Optional<Map<String, String>> addDatasetMeta(File mf) {
    var emlData = new HashMap<String, String>();
    try {
      var xmlEventReader = xmlFactory.createXMLEventReader(new FileInputStream(mf));
      while (xmlEventReader.hasNext()) {
        retrieveEmlData(xmlEventReader, emlData);
      }
    } catch (FileNotFoundException e) {
      log.error("Unable to find EML file for dataset at location: {}", mf.getAbsolutePath(), e);
    } catch (XMLStreamException e) {
      log.error("Unable to process EML", e);
    }
    return emlData.isEmpty() ? Optional.empty() : Optional.of(emlData);
  }

  private void retrieveEmlData(XMLEventReader xmlEventReader, HashMap<String, String> emlData)
      throws XMLStreamException {
    var element = xmlEventReader.nextEvent();
    if (isStartElement(element, "title")) {
      retrieveTitle(xmlEventReader, emlData);
    }
    if (isStartElement(element, "intellectualRights")) {
      var license = retrieveLicense(xmlEventReader);
      if (license != null) {
        emlData.put(EML_LICENSE, license);
      }
    }
  }

  private String retrieveLicense(XMLEventReader xmlEventReader) throws XMLStreamException {
    while (xmlEventReader.hasNext()) {
      var element = xmlEventReader.nextEvent();
      if (isStartElement(element, "ulink")) {
        var attribute = element.asStartElement().getAttributeByName(QName.valueOf("url"));
        if (attribute != null) {
          var url = attribute.getValue();
          log.debug("Found the license url in eml: {}", url);
          return url;
        }
      } else if (isStartElement(element, "citetitle")) {
        var title = xmlEventReader.nextEvent().asCharacters().getData();
        log.debug("Found license title in eml: {}", title);
        return title;
      } else if (isStartElement(element, "pubDate")) {
        return "";
      }
    }
    return "";
  }

  /*
  For Media use the information in the extensions if available, otherwise look for associatedMedia.
  Prioritise AC_Multimedia over GBIF_Multimedia if both are present.
  Extensions and/or associatedMedia cannot be mixed.
  */
  private List<DigitalMediaEvent> processMedia(String recordId, JsonNode fullDigitalSpecimen,
      String organisationId) throws OrganisationException {
    var extensions = fullDigitalSpecimen.get(EXTENSIONS);
    if (extensions != null) {
      if (extensions.get(AC_MULTIMEDIA) != null) {
        var imageArray = extensions.get(AC_MULTIMEDIA);
        addDatasetMetadata(imageArray, fullDigitalSpecimen);
        return extractMultiMedia(recordId, imageArray, organisationId);
      } else if (extensions.get(GBIF_MULTIMEDIA) != null) {
        var imageArray = extensions.get(GBIF_MULTIMEDIA);
        addDatasetMetadata(imageArray, fullDigitalSpecimen);
        return extractMultiMedia(recordId, imageArray, organisationId);
      }
    }
    if (fullDigitalSpecimen.get(DWC_ASSOCIATED_MEDIA) != null) {
      return publishAssociatedMedia(recordId,
          fullDigitalSpecimen.get(DWC_ASSOCIATED_MEDIA).asString(), organisationId,
          fullDigitalSpecimen.get(EML_LICENSE));
    }
    return List.of();
  }

  private void addDatasetMetadata(JsonNode imageArray, JsonNode fullDigitalSpecimen) {
    for (JsonNode jsonNode : imageArray) {
      var imageNode = (ObjectNode) jsonNode;
      if (fullDigitalSpecimen.get(EML_LICENSE) != null) {
        imageNode.set(EML_LICENSE, fullDigitalSpecimen.get(EML_LICENSE));
      }
    }
  }

  private List<DigitalMediaEvent> extractMultiMedia(String recordId, JsonNode imageArray,
      String organisationId) {
    var digitalMediaEvents = new ArrayList<DigitalMediaEvent>();
    for (var image : imageArray) {
      try {
        var digitalMedia = digitalSpecimenDirector.assembleDigitalMedia(true, image,
            organisationId);
        checkIfMediaComplies(digitalMedia);
        var digitalMediaEvent = new DigitalMediaEvent(masProperties.getMediaMass(),
            new DigitalMediaWrapper(
                fdoProperties.getDigitalMediaType(),
                digitalMedia,
                image), masProperties.getForceMasSchedule());
        digitalMediaEvents.add(digitalMediaEvent);
      } catch (DiSSCoDataException e) {
        log.warn(
            "Digital Media connected to Digital Specimen: {} does not comply with requirements: {}",
            recordId, image, e);
      }
    }
    return digitalMediaEvents;
  }

  private List<DigitalMediaEvent> publishAssociatedMedia(String recordId,
      String associatedMedia, String organisationId, JsonNode licenseNode)
      throws OrganisationException {
    log.debug("Digital Specimen: {}, has associatedMedia {}", recordId,
        associatedMedia);
    var mediaUrls = new LinkedHashSet<>(Arrays.asList(associatedMedia.split("\\|")));
    var digitalMedia = new ArrayList<DigitalMediaEvent>();
    for (var mediaUrl : mediaUrls) {
      var mediaNode = mapper.createObjectNode()
          .put("ac:accessURI", mediaUrl)
          .set(EML_LICENSE, licenseNode);
      var media = digitalSpecimenDirector.assembleDigitalMedia(true,
          mediaNode, organisationId);
      try {
        checkIfMediaComplies(media);
        var digitalMediaEvent = new DigitalMediaEvent(masProperties.getMediaMass(),
            new DigitalMediaWrapper(
                fdoProperties.getDigitalMediaType(),
                media,
                mediaNode), masProperties.getForceMasSchedule());
        digitalMedia.add(digitalMediaEvent);
      } catch (DiSSCoDataException e) {
        log.warn(
            "Digital Media connect to Digital Specimen: {} does not comply with requirements: {}",
            recordId, media, e);
      }
    }
    return digitalMedia;
  }

  private Pair<DigitalSpecimenWrapper, List<DigitalMediaEvent>> createDigitalObjects(
      JsonNode fullRecord) throws DiSSCoDataException {
    var ds = digitalSpecimenDirector.assembleDigitalSpecimenTerm(fullRecord, true);
    checkIfSpecimenComplies(ds);
    return Pair.of(new DigitalSpecimenWrapper(
            ds.getOdsNormalisedPhysicalSpecimenID(),
            fdoProperties.getDigitalSpecimenType(),
            ds,
            cleanupRedundantFields(fullRecord)),
        processMedia(ds.getOdsNormalisedPhysicalSpecimenID(), fullRecord, ds.getOdsOrganisationID())
    );
  }

  private JsonNode cleanupRedundantFields(JsonNode fullRecord) {
    var originalData = (ObjectNode) fullRecord.deepCopy();
    originalData.remove("ods:taxonIdentificationIndex");
    ObjectNode extensions = (ObjectNode) originalData.get(EXTENSIONS);
    if (extensions != null) {
      extensions.remove(List.of(GBIF_MULTIMEDIA, AC_MULTIMEDIA));
    }
    return originalData;
  }

  private Collection<List<String>> prepareChunks(Set<String> inputList, int chunkSize) {
    AtomicInteger counter = new AtomicInteger();
    return inputList.stream()
        .collect(Collectors.groupingBy(_ -> counter.getAndIncrement() / chunkSize)).values();
  }

  private Set<String> postArchiveToDatabase(Archive archive) throws DisscoRepositoryException {
    var tableNames = generateTableNames(archive);
    createTempTables(tableNames);
    log.info("Created tables: {}", tableNames);
    var idList = postCore(archive.getCore());
    postExtensions(archive.getExtensions(), idList);
    return idList;
  }

  private void removeTempTables(Archive archive) {
    var tableNames = generateTableNames(archive);
    for (var tableName : tableNames) {
      dwcaRepository.deleteTable(tableName.getLeft());
    }
  }

  private List<Pair<String, Term>> generateTableNames(Archive archive) {
    var list = new ArrayList<Pair<String, Term>>();
    list.add(Pair.of(getTableName(archive.getCore(), true), archive.getCore().getRowType()));
    for (var extension : archive.getExtensions()) {
      list.add(Pair.of(getTableName(extension, false), extension.getRowType()));
    }
    return list;
  }

  private String getTableName(ArchiveFile archiveFile, boolean isCore) {
    var fullSourceSystemId = sourceSystemComponent.getSourceSystemID();
    var tableType = isCore ? "_core_" : "_extension_";
    var minifiedSourceSystemId = fullSourceSystemId.substring(fullSourceSystemId.indexOf('/') + 1)
        .replace("-", "_");
    var tableName = "temp" + tableType + (minifiedSourceSystemId + "_" + archiveFile.getRowType()
        .simpleName()).toLowerCase()
        .replace(":", "_");
    tableName = tableName.replace("/", "_");
    return tableName.replace(".", "_");
  }

  private void createTempTables(List<Pair<String, Term>> tableNames) {
    for (var tableName : tableNames) {
      dwcaRepository.createTable(tableName.getLeft(), tableName.getRight());
    }
  }

  private Set<String> postCore(ArchiveFile core) {
    var dbRecords = new ArrayList<Pair<String, JsonNode>>();
    var idList = new HashSet<String>();
    for (var rec : core) {
      idList.add(rec.id());
      var json = convertToJson(core, rec);
      json.set(EXTENSIONS, mapper.createObjectNode());
      dbRecords.add(Pair.of(rec.id(), json));
      if (dbRecords.size() % 10000 == 0) {
        postToDatabase(core, dbRecords, true);
      }
    }
    if (!dbRecords.isEmpty()) {
      postToDatabase(core, dbRecords, true);
    }
    log.info("Finished posting core archive to database, total records: {}", idList.size());
    return idList;
  }

  private void postToDatabase(ArchiveFile archiveFile,
      ArrayList<Pair<String, JsonNode>> dbRecords, boolean isCore) {
    log.info("Persisting {} records to database", dbRecords.size());
    dwcaRepository.postRecords(getTableName(archiveFile, isCore), archiveFile.getRowType(),
        dbRecords);
    dbRecords.clear();
  }

  private void postExtensions(Set<ArchiveFile> extensions, Set<String> idsList) {
    var dbRecords = new ArrayList<Pair<String, JsonNode>>();
    for (var extension : extensions) {
      log.info("Processing records of extension: {}", extension.getRowType().toString());
      for (var rec : extension) {
        if (idsList.contains(rec.id())) {
          dbRecords.add(Pair.of(rec.id(), convertToJson(extension, rec)));
          if (dbRecords.size() % 10000 == 0) {
            postToDatabase(extension, dbRecords, false);
          }
        }
      }
      if (!dbRecords.isEmpty()) {
        postToDatabase(extension, dbRecords, false);
      }
    }
    log.info("Finished posting extensions archive to database");
  }

  private ObjectNode convertToJson(ArchiveFile core, Record rec) {
    var data = mapper.createObjectNode();
    data.put(DwcaTerm.ID.prefixedName(), rec.id());
    for (var field : core.getFields().keySet()) {
      if (rec.value(field) != null) {
        data.put(field.prefixedName(), rec.value(field));
      }
    }
    return data;
  }

}
