package org.snomed.snowstorm.core.rf2.export;

import co.elastic.clients.elasticsearch._types.SortOptions;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch._types.query_dsl.RangeQuery;
import com.google.common.collect.Sets;
import io.kaicode.elasticvc.api.BranchCriteria;
import io.kaicode.elasticvc.api.BranchService;
import io.kaicode.elasticvc.api.VersionControlHelper;
import io.kaicode.elasticvc.domain.Metadata;
import org.apache.tomcat.util.http.fileupload.util.Streams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.snomed.snowstorm.core.data.domain.*;
import org.snomed.snowstorm.core.data.domain.jobs.ExportConfiguration;
import org.snomed.snowstorm.core.data.domain.jobs.ExportStatus;
import org.snomed.snowstorm.core.data.repositories.ExportConfigurationRepository;
import org.snomed.snowstorm.core.data.services.*;
import org.snomed.snowstorm.core.rf2.RF2Type;
import org.snomed.snowstorm.core.util.DateUtil;
import org.snomed.snowstorm.core.util.TimerUtil;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.client.elc.NativeQueryBuilder;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHitsIterator;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.bool;
import static io.kaicode.elasticvc.api.ComponentService.LARGE_PAGE;
import static io.kaicode.elasticvc.helper.QueryHelper.*;
import static java.lang.String.format;
import static org.snomed.snowstorm.core.data.domain.Concepts.LANG_REFSET;

@Service
public class ExportService {

	private final VersionControlHelper versionControlHelper;
	private final ElasticsearchOperations elasticsearchOperations;
	private final QueryService queryService;
	private final ExportConfigurationRepository exportConfigurationRepository;
	private final BranchService branchService;
	private final BranchMetadataHelper branchMetadataHelper;
	private final CodeSystemService codeSystemService;
	private final ExecutorService executorService;
	private final SBranchService sBranchService;


	public ExportService(VersionControlHelper versionControlHelper, ElasticsearchOperations elasticsearchOperations, QueryService queryService,
						 ExportConfigurationRepository exportConfigurationRepository, BranchService branchService,
						 BranchMetadataHelper branchMetadataHelper, CodeSystemService codeSystemService, ExecutorService executorService, SBranchService sBranchService) {
		this.versionControlHelper = versionControlHelper;
		this.elasticsearchOperations = elasticsearchOperations;
		this.queryService = queryService;
		this.exportConfigurationRepository = exportConfigurationRepository;
		this.branchService = branchService;
		this.branchMetadataHelper = branchMetadataHelper;
		this.codeSystemService = codeSystemService;
		this.executorService = executorService;
		this.sBranchService = sBranchService;
	}

	private static final String LEGACY_ASSOCIATION_REFSET_NAME = "AssociationReference";
	private static final String ASSOCIATION_REFSET_NAME = "Association";
	private static final String LEGACY_SIMPLE_REFSET_NAME = "SimpleRefset";
	private static final String SIMPLE_REFSET_NAME = "Simple";
	private static final String TERMINOLOGY_FOLDER = "Terminology/";

	private final Set<String> refsetTypesRequiredForClassification = Sets.newHashSet(Concepts.REFSET_MRCM_ATTRIBUTE_DOMAIN, Concepts.OWL_EXPRESSION_TYPE_REFERENCE_SET, Concepts.MODULE_DEPENDENCY_REFERENCE_SET);

	private final Logger logger = LoggerFactory.getLogger(getClass());

	public String createJob(ExportConfiguration exportConfiguration) {
		if (exportConfiguration.getType() == RF2Type.FULL) {
			throw new IllegalArgumentException("FULL RF2 export is not implemented.");
		}
		if (exportConfiguration.getStartEffectiveTime() != null && exportConfiguration.getType() != RF2Type.SNAPSHOT) {
			throw new IllegalArgumentException("The startEffectiveTime parameter can only be used with the SNAPSHOT export type.");
		}
		branchService.findBranchOrThrow(exportConfiguration.getBranchPath());
		exportConfiguration.setId(UUID.randomUUID().toString());
		exportConfiguration.setStatus(ExportStatus.PENDING);
		if (exportConfiguration.getFilenameEffectiveDate() == null) {
			exportConfiguration.setFilenameEffectiveDate(DateUtil.DATE_STAMP_FORMAT.format(new Date()));
		}
		exportConfigurationRepository.save(exportConfiguration);
		return exportConfiguration.getId();
	}

	public ExportConfiguration getExportJobOrThrow(String exportId) {
		Optional<ExportConfiguration> config = exportConfigurationRepository.findById(exportId);
		if (config.isEmpty()) {
			throw new NotFoundException("Export job not found.");
		}
		return config.get();
	}

	public void exportRF2Archive(ExportConfiguration exportConfiguration, OutputStream outputStream) throws ExportException {
		synchronized (this) {
			if (exportConfiguration.getStartDate() != null) {
				throw new IllegalStateException("Export already started.");
			}

			if (branchService.findBranchOrThrow(exportConfiguration.getBranchPath()).isLocked()) {
				throw new IllegalStateException(format("Branch %s is already locked", exportConfiguration.getBranchPath()));
			}

			exportConfiguration.setStartDate(new Date());
			exportConfiguration.setStatus(ExportStatus.RUNNING);
			exportConfigurationRepository.save(exportConfiguration);
		}

		File exportFile;
		try {
			exportFile = exportRF2ArchiveFile(exportConfiguration.getBranchPath(), exportConfiguration.getFilenameEffectiveDate(),
					exportConfiguration.getType(), exportConfiguration.isConceptsAndRelationshipsOnly(), exportConfiguration.isLanguageOnly(), exportConfiguration.isUnpromotedChangesOnly(),
					exportConfiguration.getTransientEffectiveTime(), exportConfiguration.getStartEffectiveTime(), exportConfiguration.getModuleIds(),
					exportConfiguration.isLegacyZipNaming(), exportConfiguration.getRefsetIds(), exportConfiguration.getId());
		} catch (ExportException | IllegalStateException e) {
			exportConfiguration.setStatus(ExportStatus.FAILED);
			exportConfigurationRepository.save(exportConfiguration);
			throw e;
		}

		logger.debug("Transmitting {} export file {}", exportConfiguration.getId(), exportFile);
		try (FileInputStream inputStream = new FileInputStream(exportFile)) {
			long fileSize = Files.size(exportFile.toPath());
			long bytesTransferred = Streams.copy(inputStream, outputStream, false);
			exportConfiguration.setStatus(ExportStatus.COMPLETED);
			exportConfigurationRepository.save(exportConfiguration);
			logger.debug("Transmitted {}bytes (file size = {}bytes) for export {}", bytesTransferred, fileSize, exportConfiguration.getId());
		} catch (IOException e) {
			exportConfiguration.setStatus(ExportStatus.FAILED);
			exportConfigurationRepository.save(exportConfiguration);
			throw new ExportException("Failed to copy RF2 data into output stream.", e);
		} finally {
			try {
				Files.delete(exportFile.toPath());
				logger.debug("Deleted {} export file {}", exportConfiguration.getId(), exportFile);
			} catch (IOException e) {
				logger.warn("Failed to delete temporary file {}", exportFile.getAbsolutePath(), e);
			}
		}
	}

	public File exportRF2ArchiveFile(String branchPath, String filenameEffectiveDate, RF2Type exportType, boolean forClassification) throws ExportException {
		return exportRF2ArchiveFile(branchPath, filenameEffectiveDate, exportType, forClassification, false, false, null, null, new HashSet<>(), true, new HashSet<>(), null);
	}

	public void exportRF2ArchiveAsync(ExportConfiguration exportConfiguration) {
		executorService.execute(() -> {
			synchronized (this) {
				if (exportConfiguration.getStartDate() != null) {
					throw new IllegalStateException("Export already started.");
				}

				exportConfiguration.setStartDate(new Date());
				exportConfiguration.setStatus(ExportStatus.RUNNING);
				exportConfigurationRepository.save(exportConfiguration);
			}

			File file = null;
			try {
				file = exportRF2ArchiveFile(exportConfiguration.getBranchPath(), exportConfiguration.getFilenameEffectiveDate(),
						exportConfiguration.getType(), exportConfiguration.isConceptsAndRelationshipsOnly(), exportConfiguration.isLanguageOnly(),
						exportConfiguration.isUnpromotedChangesOnly(),
						exportConfiguration.getTransientEffectiveTime(), exportConfiguration.getStartEffectiveTime(), exportConfiguration.getModuleIds(),
						exportConfiguration.isLegacyZipNaming(), exportConfiguration.getRefsetIds(), exportConfiguration.getId());

				exportConfiguration.setExportFilePath(file.getAbsolutePath());
				exportConfiguration.setStatus(ExportStatus.COMPLETED);
			} catch (ExportException | SecurityException | IllegalStateException e) {
				exportConfiguration.setExportFilePath(null);
				exportConfiguration.setStatus(ExportStatus.FAILED);
			} finally {
				exportConfigurationRepository.save(exportConfiguration);
				if (file != null) {
					file.deleteOnExit();
				}
			}
		});
	}

	@Scheduled(fixedDelayString = "${export.async.cleanup-interval-ms:600000}")
	public void cleanUpExpiredArchives() {
		try {
			long now = System.currentTimeMillis();
			Date yesterday = new Date(now - TimeUnit.DAYS.toMillis(1));
			Date sixDaysAgo = new Date(now - TimeUnit.DAYS.toMillis(6));
			PageRequest page = PageRequest.of(0, 1_000, Sort.by(Sort.Direction.DESC, "startDate"));
			for (ExportConfiguration config : exportConfigurationRepository.findByStartDateBetweenAndStatusIn(sixDaysAgo, yesterday, List.of(ExportStatus.COMPLETED, ExportStatus.RUNNING), page)) {
				if (deleteArchiveFile(config.getExportFilePath())) {
					logger.info("Deleted expired export archive {} for branch {} started {}", config.getId(), config.getBranchPath(), config.getStartDate());
				}
				config.setStatus(ExportStatus.EXPIRED);
				exportConfigurationRepository.save(config);
			}
		} catch (Exception e) {
			logger.error("Failed to clean up expired export archives.", e);
		}
	}

	private boolean deleteArchiveFile(String path) {
		if (path != null) {
			try {
				return Files.deleteIfExists(Path.of(path));
			} catch (IOException e) {
				logger.warn("Failed to delete expired export archive {}", path, e);
			}
		}
		return false;
	}

	public void copyRF2Archive(ExportConfiguration exportConfiguration, OutputStream outputStream) {
		File archive = new File(exportConfiguration.getExportFilePath());
		if (archive.isFile()) {
			try (FileInputStream inputStream = new FileInputStream(archive)) {
				long fileSize = Files.size(archive.toPath());
				long bytesTransferred = Streams.copy(inputStream, outputStream, false);
				logger.info("Transmitted " + bytesTransferred + "bytes (file size = " + fileSize + "bytes) for export " + exportConfiguration.getId());
			} catch (IOException e) {
				throw new ExportException("Failed to copy RF2 data into output stream.", e);
			} finally {
				try {
					Files.delete(archive.toPath());
					logger.info("Deleted {} export file.", exportConfiguration.getId());
					exportConfiguration.setStatus(ExportStatus.DOWNLOADED);
					exportConfigurationRepository.save(exportConfiguration);
				} catch (IOException e) {
					logger.error("Failed to delete {} export file.", exportConfiguration.getId(), e);
				}
			}
		} else {
			exportConfiguration.setStatus(ExportStatus.FAILED);
			exportConfigurationRepository.save(exportConfiguration);
		}
	}

	private File exportRF2ArchiveFile(String branchPath, String filenameEffectiveDate, RF2Type exportType, boolean forClassification,
									  boolean languageOnly, boolean unpromotedChangesOnly, String transientEffectiveTime, String startEffectiveTime, Set<String> moduleIds,
									  boolean legacyZipNaming, Set<String> refsetIds, String exportId) throws ExportException {

		if (exportType == RF2Type.FULL) {
			throw new IllegalArgumentException("FULL RF2 export is not implemented.");
		}

		String exportStr = exportId == null ? "" : (" - " + exportId);
		logger.info("Starting {} export of {}{}", exportType, branchPath, exportStr);
		Date startTime = new Date();

		BranchCriteria allContentBranchCriteria = versionControlHelper.getBranchCriteria(branchPath);
		BranchCriteria selectionBranchCriteria = unpromotedChangesOnly ? versionControlHelper.getChangesOnBranchCriteria(branchPath) : allContentBranchCriteria;

		String entryDirectoryPrefix = "SnomedCT_Export/RF2Release/";
		String codeSystemRF2Name = "INT";
		final CodeSystem codeSystem = codeSystemService.findClosestCodeSystemUsingAnyBranch(branchPath, false);
		if (!legacyZipNaming) {
			entryDirectoryPrefix = format("SnomedCT_Export/%s/", exportType.getName());

			if (codeSystem != null && codeSystem.getShortCode() != null) {
				codeSystemRF2Name = codeSystem.getShortCode();
			}
		}
		final boolean legacyNamingConvention = codeSystem == null || codeSystem.isLegacyNamingConvention();
		final boolean includeAdditionalConcreteRelationships = isAdditionalConcreteRelationshipsSupported(branchPath);

		branchService.lockBranch(branchPath, branchMetadataHelper.getBranchLockMetadata("Exporting RF2 " + exportType.getName()));
		try {
			File exportFile = File.createTempFile("export-" + new Date().getTime(), ".zip");
			try (ZipOutputStream zipOutputStream = new ZipOutputStream(new FileOutputStream(exportFile))) {

				boolean refsetOnlyExport = refsetIds != null && !refsetIds.isEmpty();

				if (!refsetOnlyExport) {
					// Write Concepts
					int conceptLines = exportComponents(Concept.class, entryDirectoryPrefix, TERMINOLOGY_FOLDER, "sct2_Concept_", filenameEffectiveDate, exportType, zipOutputStream,
							getContentQuery(exportType, moduleIds, startEffectiveTime, selectionBranchCriteria.getEntityBranchCriteria(Concept.class)).build()._toQuery(), transientEffectiveTime, null, codeSystemRF2Name, null);
					logger.info("{} concept states exported", conceptLines);

					if (!forClassification) {
						// Write Descriptions
						Query descriptionBranchCriteria = selectionBranchCriteria.getEntityBranchCriteria(Description.class);
						BoolQuery.Builder descriptionContentQuery = getContentQuery(exportType, moduleIds, startEffectiveTime, descriptionBranchCriteria);
						descriptionContentQuery.mustNot(termQuery(Description.Fields.TYPE_ID, Concepts.TEXT_DEFINITION));
						int descriptionLines = exportComponents(Description.class, entryDirectoryPrefix, TERMINOLOGY_FOLDER, "sct2_Description_", filenameEffectiveDate, exportType, zipOutputStream,
								descriptionContentQuery.build()._toQuery(), transientEffectiveTime, null, codeSystemRF2Name, null);
						logger.info("{} description states exported", descriptionLines);

						// Write Text Definitions
						BoolQuery.Builder textDefinitionContentQuery = getContentQuery(exportType, moduleIds, startEffectiveTime, descriptionBranchCriteria);
						textDefinitionContentQuery.must(termQuery(Description.Fields.TYPE_ID, Concepts.TEXT_DEFINITION));
						int textDefinitionLines = exportComponents(Description.class, entryDirectoryPrefix, TERMINOLOGY_FOLDER, "sct2_TextDefinition_", filenameEffectiveDate, exportType, zipOutputStream,
								textDefinitionContentQuery.build()._toQuery(), transientEffectiveTime, null, codeSystemRF2Name, null);
						logger.info("{} text defintion states exported", textDefinitionLines);
					}

					if (!languageOnly) {
						exportRelationshipsAllTypes(filenameEffectiveDate, exportType, transientEffectiveTime, startEffectiveTime, moduleIds,
								selectionBranchCriteria, entryDirectoryPrefix, zipOutputStream, codeSystemRF2Name, includeAdditionalConcreteRelationships);
						// Write Identifiers
						exportIdentifiers(filenameEffectiveDate, exportType, transientEffectiveTime, startEffectiveTime, moduleIds,
								selectionBranchCriteria, entryDirectoryPrefix, zipOutputStream, codeSystemRF2Name);
					}
				}

				// Write Reference Sets
				exportRefsetMembers(branchPath, filenameEffectiveDate, exportType, forClassification, languageOnly, transientEffectiveTime, startEffectiveTime,
						moduleIds, refsetIds, allContentBranchCriteria, selectionBranchCriteria, refsetOnlyExport, entryDirectoryPrefix, zipOutputStream, codeSystemRF2Name, legacyNamingConvention);
			}

			logger.info("{} export of {}{} complete in {} seconds.", exportType, branchPath, exportStr, TimerUtil.secondsSince(startTime));
			return exportFile;
		} catch (IOException e) {
			throw new ExportException("Failed to write RF2 zip file.", e);
		} finally {
			branchService.unlock(branchPath);
		}
	}

	private boolean isAdditionalConcreteRelationshipsSupported(String branchPath) {
		// Branch metadata is inherited, so this can be switched on for a code system, project or task
		Metadata metadata = branchService.findBranchOrThrow(branchPath, true).getMetadata();
		return metadata != null && Boolean.parseBoolean(metadata.getString(BranchMetadataKeys.SUPPORT_ADDITIONAL_CONCRETE_RELATIONSHIPS));
	}

	private void exportRelationshipsAllTypes(String filenameEffectiveDate, RF2Type exportType, String transientEffectiveTime, String startEffectiveTime, Set<String> moduleIds, BranchCriteria selectionBranchCriteria, String entryDirectoryPrefix, ZipOutputStream zipOutputStream, String codeSystemRF2Name, boolean includeAdditionalConcreteRelationships) {
		// Write Stated Relationships
		Query relationshipBranchCritera = selectionBranchCriteria.getEntityBranchCriteria(Relationship.class);
		BoolQuery.Builder relationshipQuery = getContentQuery(exportType, moduleIds, startEffectiveTime, relationshipBranchCritera);
		relationshipQuery.must(termQuery(Relationship.Fields.CHARACTERISTIC_TYPE_ID, Concepts.STATED_RELATIONSHIP));
		int statedRelationshipLines = exportComponents(Relationship.class, entryDirectoryPrefix, TERMINOLOGY_FOLDER, "sct2_StatedRelationship_", filenameEffectiveDate, exportType, zipOutputStream,
				relationshipQuery.build()._toQuery(), transientEffectiveTime, null, codeSystemRF2Name, null);
		logger.info("{} stated relationship states exported", statedRelationshipLines);

		// Write Inferred non-concrete Relationships
		relationshipQuery = getContentQuery(exportType, moduleIds, startEffectiveTime, relationshipBranchCritera);
		// Not 'stated' will include inferred and additional
		relationshipQuery.mustNot(termQuery(Relationship.Fields.CHARACTERISTIC_TYPE_ID, Concepts.STATED_RELATIONSHIP));
		relationshipQuery.must(existsQuery(Relationship.Fields.DESTINATION_ID));
		int inferredRelationshipLines = exportComponents(Relationship.class, entryDirectoryPrefix, TERMINOLOGY_FOLDER, "sct2_Relationship_", filenameEffectiveDate, exportType, zipOutputStream,
				relationshipQuery.build()._toQuery(), transientEffectiveTime, null, codeSystemRF2Name, null);
		logger.info("{} inferred (non-concrete) and additional relationship states exported", inferredRelationshipLines);

		// Write Concrete Inferred Relationships, plus concrete additional relationships where the branch supports them
		relationshipQuery = getContentQuery(exportType, moduleIds, startEffectiveTime, relationshipBranchCritera);
		if (includeAdditionalConcreteRelationships) {
			relationshipQuery.mustNot(termQuery(Relationship.Fields.CHARACTERISTIC_TYPE_ID, Concepts.STATED_RELATIONSHIP));
		} else {
			relationshipQuery.must(termQuery(Relationship.Fields.CHARACTERISTIC_TYPE_ID, Concepts.INFERRED_RELATIONSHIP));
		}
		relationshipQuery.must(existsQuery(Relationship.Fields.VALUE));
		int inferredConcreteRelationshipLines = exportComponents(Relationship.class, entryDirectoryPrefix, TERMINOLOGY_FOLDER, "sct2_RelationshipConcreteValues_", filenameEffectiveDate, exportType,
				zipOutputStream,
				relationshipQuery.build()._toQuery(), transientEffectiveTime, null, codeSystemRF2Name, null);
		logger.info("{} concrete inferred relationship states exported", inferredConcreteRelationshipLines);
	}

	private void exportIdentifiers(String filenameEffectiveDate, RF2Type exportType, String transientEffectiveTime, String startEffectiveTime, Set<String> moduleIds, BranchCriteria selectionBranchCriteria, String entryDirectoryPrefix, ZipOutputStream zipOutputStream, String codeSystemRF2Name) {
		BoolQuery.Builder identifierContentQuery = getContentQuery(exportType, moduleIds, startEffectiveTime, selectionBranchCriteria.getEntityBranchCriteria(Identifier.class));
		int identifierLines = exportComponents(Identifier.class, entryDirectoryPrefix, TERMINOLOGY_FOLDER, "sct2_Identifier_", filenameEffectiveDate, exportType, zipOutputStream,
				identifierContentQuery.build()._toQuery(), transientEffectiveTime, null, codeSystemRF2Name, null);
		logger.info("{} identifier states exported", identifierLines);
	}

	private void exportRefsetMembers(String branchPath, String filenameEffectiveDate, RF2Type exportType, boolean forClassification, boolean languageOnly, String transientEffectiveTime,
									 String startEffectiveTime, Set<String> moduleIds, Set<String> refsetIds, BranchCriteria allContentBranchCriteria, BranchCriteria selectionBranchCriteria, boolean refsetOnlyExport, String entryDirectoryPrefix, ZipOutputStream zipOutputStream, String codeSystemRF2Name,
									 boolean legacyNamingConvention) {

		List<ReferenceSetType> referenceSetTypes = getReferenceSetTypes(allContentBranchCriteria.getEntityBranchCriteria(ReferenceSetType.class)).stream()
				.filter(type -> !forClassification || refsetTypesRequiredForClassification.contains(type.getConceptId()))
				.filter(type -> !languageOnly || LANG_REFSET.equals(type.getConceptId()))
				.toList();

		logger.info("{} Reference Set Types found for this export: {}", referenceSetTypes.size(), referenceSetTypes);

		Query memberBranchCriteria = selectionBranchCriteria.getEntityBranchCriteria(ReferenceSetMember.class);
		for (ReferenceSetType referenceSetType : referenceSetTypes) {
			List<Long> refsetsOfThisType = new ArrayList<>(queryService.findDescendantIdsAsUnion(allContentBranchCriteria, true, Collections.singleton(Long.parseLong(referenceSetType.getConceptId()))));
			refsetsOfThisType.add(Long.parseLong(referenceSetType.getConceptId()));
			for (Long refsetToExport : refsetsOfThisType) {
				exportRefset(branchPath, filenameEffectiveDate, exportType, transientEffectiveTime, startEffectiveTime, moduleIds, refsetIds, refsetOnlyExport, entryDirectoryPrefix, zipOutputStream, codeSystemRF2Name, legacyNamingConvention, referenceSetType, refsetToExport, memberBranchCriteria, refsetsOfThisType);
			}
		}
	}

	private void exportRefset(String branchPath, String filenameEffectiveDate, RF2Type exportType, String transientEffectiveTime,
							  String startEffectiveTime, Set<String> moduleIds, Set<String> refsetIds, boolean refsetOnlyExport, String entryDirectoryPrefix,
							  ZipOutputStream zipOutputStream, String codeSystemRF2Name, boolean legacyNamingConvention, ReferenceSetType referenceSetType, Long refsetToExport, Query memberBranchCriteria,
							  List<Long> refsetsOfThisType) {

		if (!refsetOnlyExport || refsetIds.contains(refsetToExport.toString())) {
			BoolQuery.Builder memberQueryBuilder = getContentQuery(exportType, getModuleIdsForExport(moduleIds, refsetToExport, branchPath), startEffectiveTime, memberBranchCriteria);
			memberQueryBuilder.must(termQuery(ReferenceSetMember.Fields.REFSET_ID, refsetToExport));
			Query memberQuery = memberQueryBuilder.build()._toQuery();
			long memberCount = elasticsearchOperations.count(getNativeSearchQuery(memberQuery), ReferenceSetMember.class);
			if (memberCount > 0) {
				logger.info("Exporting Reference Set {} {} with {} members", refsetToExport, referenceSetType.getName(), memberCount);
				String exportDir = referenceSetType.getExportDir();
				String entryDirectory = !exportDir.startsWith("/") ? "Refset/" + exportDir + "/" : exportDir.substring(1) + "/";
				String entryFilenamePrefix = (!entryDirectory.startsWith(TERMINOLOGY_FOLDER) ? "der2_" : "sct2_") + referenceSetType.getFieldTypes() + "Refset_" + getRefsetFileName(referenceSetType.getName(), legacyNamingConvention) + (refsetsOfThisType.size() > 1 ? refsetToExport : "");
				exportComponents(
						ReferenceSetMember.class,
						entryDirectoryPrefix, entryDirectory,
						entryFilenamePrefix,
						filenameEffectiveDate,
						exportType,
						zipOutputStream,
						memberQuery,
						transientEffectiveTime,
						referenceSetType.getFieldNameList(),
						codeSystemRF2Name,
						null);
			}
		}
	}

	/**
	 * The refset name used in the content sub type of a refset file name. The legacy naming convention uses the
	 * configured refset type name as it is. The new naming convention renames {@code AssociationReference} to
	 * {@code Association} and {@code SimpleRefset} to {@code Simple}.
	 *
	 * @param refsetTypeName         the configured refset type name, for example {@code AssociationReference}
	 * @param legacyNamingConvention whether the code system of the exported branch uses the legacy naming convention
	 */
	static String getRefsetFileName(String refsetTypeName, boolean legacyNamingConvention) {
		if (legacyNamingConvention || refsetTypeName == null) {
			return refsetTypeName;
		}
		if (refsetTypeName.endsWith(LEGACY_ASSOCIATION_REFSET_NAME)) {
			return replaceSuffix(refsetTypeName, LEGACY_ASSOCIATION_REFSET_NAME, ASSOCIATION_REFSET_NAME);
		}
		if (refsetTypeName.endsWith(LEGACY_SIMPLE_REFSET_NAME)) {
			return replaceSuffix(refsetTypeName, LEGACY_SIMPLE_REFSET_NAME, SIMPLE_REFSET_NAME);
		}
		return refsetTypeName;
	}

	private static String replaceSuffix(String value, String suffix, String replacement) {
		return value.substring(0, value.length() - suffix.length()) + replacement;
	}

	public String getFilename(ExportConfiguration exportConfiguration) {
		return format("snomed-%s-%s-%s.zip",
				exportConfiguration.getBranchPath().replace("/", "_"),
				exportConfiguration.getFilenameEffectiveDate(),
				exportConfiguration.getType().getName());
	}

	private BoolQuery.Builder getContentQuery(RF2Type exportType, Set<String> moduleIds, String startEffectiveTime, Query branchCriteria) {
		BoolQuery.Builder contentQuery = bool().must(branchCriteria);
		if (exportType == RF2Type.DELTA) {
			contentQuery.mustNot(existsQuery(SnomedComponent.Fields.EFFECTIVE_TIME));
		}
		if (!CollectionUtils.isEmpty(moduleIds)) {
			contentQuery.must(termsQuery(SnomedComponent.Fields.MODULE_ID, moduleIds));
		}
		if (startEffectiveTime != null) {
			contentQuery.must(bool(b -> b
					.should(bool(bq -> bq.mustNot(existsQuery(SnomedComponent.Fields.EFFECTIVE_TIME))))
					.should(RangeQuery.of(r -> r.number(nrq -> nrq.field(SnomedComponent.Fields.EFFECTIVE_TIME)
							.gte((double) Integer.parseInt(startEffectiveTime))))._toQuery())));
		}
		return contentQuery;
	}

	private <T> int exportComponents(Class<T> componentClass, String entryDirectoryPrefix, String entryDirectory, String entryFilenamePrefix, String filenameEffectiveDate,
									 RF2Type exportType, ZipOutputStream zipOutputStream, Query contentQuery, String transientEffectiveTime, List<String> extraFieldNames, String codeSystemRF2Name, ExportFilter<T> exportFilter) {

		String componentFilePath = entryDirectoryPrefix + entryDirectory + entryFilenamePrefix + format("%s_%s_%s.txt", exportType.getName(), codeSystemRF2Name, filenameEffectiveDate);
		logger.info("Exporting file {}", componentFilePath);
		logger.info("Export filter is " + (exportFilter == null ? "null" : "present"));
		try {
			// Open zip entry
			zipOutputStream.putNextEntry(new ZipEntry(componentFilePath));

			// Stream components into zip
			try (ExportWriter<T> writer = getExportWriter(componentClass, zipOutputStream, extraFieldNames, entryFilenamePrefix.contains("Concrete"));
				 SearchHitsIterator<T> componentStream = elasticsearchOperations.searchForStream(getNativeSearchQuery(contentQuery), componentClass)) {
				writer.setTransientEffectiveTime(transientEffectiveTime);
				writer.writeHeader();
				componentStream.forEachRemaining(hit -> doFilteredWrite(exportFilter, writer, hit.getContent()));
				return writer.getContentLinesWritten();
			} finally {
				// Close zip entry
				zipOutputStream.closeEntry();
			}
		} catch (IOException e) {
			throw new ExportException("Failed to write export zip entry '" + componentFilePath + "'", e);
		}
	}

	private <T> void doFilteredWrite(ExportFilter<T> exportFilter, ExportWriter<T> writer, T item) {
		if (exportFilter == null || exportFilter.isValid(item)) {
			writer.write(item);
		}
	}

	@SuppressWarnings("unchecked")
	private <T> ExportWriter<T> getExportWriter(Class<T> componentClass, OutputStream outputStream, List<String> extraFieldNames, boolean concrete) {
		if (componentClass.equals(Concept.class)) {
			return (ExportWriter<T>) new ConceptExportWriter(getBufferedWriter(outputStream));
		}
		if (componentClass.equals(Description.class)) {
			return (ExportWriter<T>) new DescriptionExportWriter(getBufferedWriter(outputStream));
		}
		if (componentClass.equals(Relationship.class)) {
			return (ExportWriter<T>) (concrete ? new ConcreteRelationshipExportWriter(getBufferedWriter(outputStream)) : new RelationshipExportWriter(getBufferedWriter(outputStream)));
		}
		if (componentClass.equals(ReferenceSetMember.class)) {
			return (ExportWriter<T>) new ReferenceSetMemberExportWriter(getBufferedWriter(outputStream), extraFieldNames);
		}
		if (componentClass.equals(Identifier.class)) {
			return (ExportWriter<T>) new IdentifierExportWriter(getBufferedWriter(outputStream));
		}
		throw new UnsupportedOperationException("Not able to export component of type " + componentClass.getCanonicalName());
	}

	private List<ReferenceSetType> getReferenceSetTypes(Query branchCriteria) {
		BoolQuery.Builder contentQuery = getContentQuery(RF2Type.SNAPSHOT, null, null, branchCriteria);
		return elasticsearchOperations.search(new NativeQueryBuilder()
						.withQuery(contentQuery.build()._toQuery())
						.withSort(SortOptions.of(s -> s.field(f -> f.field(ReferenceSetType.Fields.NAME))))
						.withPageable(LARGE_PAGE)
						.build(), ReferenceSetType.class)
				.stream().map(SearchHit::getContent).collect(Collectors.toList());
	}

	private NativeQuery getNativeSearchQuery(Query contentQuery) {
		return new NativeQueryBuilder()
				.withQuery(contentQuery)
				.withPageable(LARGE_PAGE)
				.build();
	}

	private BufferedWriter getBufferedWriter(OutputStream outputStream) {
		return new BufferedWriter(new OutputStreamWriter(outputStream));
	}

	private Set<String> getModuleIdsForExport(Set<String> moduleIds, Long refsetToExport, String branchPath) {
		if (Concepts.MODULE_DEPENDENCY_REFERENCE_SET.equals(String.valueOf(refsetToExport))) {
			Set<String> branchModules = sBranchService.getModules(branchPath);
			if (!branchModules.isEmpty()) {
				Set<String> expanded = new HashSet<>(moduleIds);
				expanded.addAll(branchModules);
				return expanded;
			}
		}

		return moduleIds;
	}
}