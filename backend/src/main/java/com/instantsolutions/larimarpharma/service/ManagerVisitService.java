package com.instantsolutions.larimarpharma.service;

import com.instantsolutions.larimarpharma.DTOs.*;
import com.instantsolutions.larimarpharma.entity.*;
import com.instantsolutions.larimarpharma.repository.*;
import com.instantsolutions.larimarpharma.utils.DateUtil;
import com.instantsolutions.larimarpharma.utils.GeoUtil;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static com.instantsolutions.larimarpharma.utils.DateUtil.*;

@Service
@RequiredArgsConstructor
@Transactional
public class ManagerVisitService {

    private final ManagerRepository managerRepository;
    private final FieldExecutiveRepository fieldExecutiveRepository;
    private final VisitRepository visitRepository;
    private final ManagerVisitRepository managerVisitRepository;
    private final DoctorRepository doctorRepository;
    private final ProductRepository productRepository;
    private final ManagerFieldExecutiveRequestRepository managerFeRequestRepository;
    private final AdminRepository adminRepository;

    @Autowired
    private FileStorageService fileStorageService;

    @Transactional
    public void assignManagerToVisit(AssignManagerVisitRequest request) {

        LocalDate visitDate = DateUtil
                .calculateVisitDateCurrentMonth(request.getWeekNumber(),request.getDayOfWeek());
        // Remove existing assignments (if any)
        List<ManagerVisit> existingAssignments =
                managerVisitRepository.findByManagerIdAndVisitDate(
                        request.getManagerId(),
                        visitDate
                );

        for (ManagerVisit mv : existingAssignments) {
            Visit originalVisit = mv.getOriginalVisit();

            if (originalVisit != null) {
                originalVisit.setManagerVisit(null);
            }

            managerVisitRepository.delete(mv);
        }

        // Fetch new FE visits
        List<Visit> visits = visitRepository.findEligibleManagerVisits(
                request.getFieldExecutiveId(),
                visitDate
        );

        System.out.println("VISIT DATE:"+visitDate);
        if (visits.isEmpty()) {

            throw new IllegalStateException("No A+ or A visits found");
        }

        Manager manager = managerRepository.findById(request.getManagerId())
                .orElseThrow(() -> new EntityNotFoundException("Manager not found"));

        FieldExecutive fe = fieldExecutiveRepository.findById(request.getFieldExecutiveId())
                .orElseThrow(() -> new EntityNotFoundException("FE not found"));

        //  Assign new visits
        for (Visit visit : visits) {

            System.out.println("VISIT ID: "+visit.getId());
            if (visit.getManagerVisit() != null) {
                continue;
            }

            ManagerVisit mv = ManagerVisit.builder()
                    .manager(manager)
                    .fieldExecutive(fe)
                    .originalVisit(visit)

                    // snapshot
                    .visitDate(visit.getVisitDate())
                    .weekNumber(visit.getWeekNumber())
                    .dayOfWeek(visit.getDayOfWeek())
                    .visitType(visit.getVisitType())
                    .status(visit.getStatus())
                    .scheduledDate(visit.getScheduledDate())

                    .doctorId(visit.getDoctor().getId())
                    .doctorName(visit.getDoctor().getName())
                    .doctorDesignation(visit.getDoctor().getDesignation())
                    .doctorCategory(visit.getDoctor().getCategory())
                    .hospitalName(visit.getDoctor().getHospitalName())
                    .build();

            managerVisitRepository.save(mv);
            visit.setManagerVisit(mv);
        }
    }

    @Transactional
    public void unassignFieldExecutiveVisits(
            Long fieldExecutiveId,
            Integer weekNumber,
            Integer dayOfWeek
    ) {

        LocalDate visitDate = DateUtil
                .calculateVisitDateCurrentMonth(weekNumber,dayOfWeek);
        List<ManagerVisit> managerVisits =
                managerVisitRepository
                        .findByFieldExecutiveIdAndVisitDate(
                                fieldExecutiveId,
                                visitDate
                        );

        if (managerVisits.isEmpty()) {
            return;
        }

        for (ManagerVisit mv : managerVisits) {
            Visit originalVisit = mv.getOriginalVisit();

            if (originalVisit != null) {
                originalVisit.setManagerVisit(null);
            }
        }

        managerVisitRepository.deleteAll(managerVisits);
    }



    @Transactional
    public ManagerVisitDto markVisit(MarkVisitRequestDto dto) {
        ManagerVisit visit = managerVisitRepository.findById(dto.getVisitId())
                .orElseThrow(() -> new EntityNotFoundException("Visit not found"));

        Doctor doctor = visit.getOriginalVisit().getDoctor();
        LocalDate today = LocalDate.now();

        // ── SAME-DAY RULE ──────────────────────────────────────────
        // Manager can only mark the visit on the scheduled visit date
        // (mirrors FE behaviour in VisitService.markVisit)
        if (visit.getVisitDate() != null && !visit.getVisitDate().equals(today)) {
            throw new IllegalStateException(
                    "Visit can only be marked on its scheduled date: " + visit.getVisitDate()
            );
        }

        // ── LOCATION VALIDATION (only for DOCTOR visits, non-MISSED) ──
        if (visit.getVisitType() == Visit.VisitType.DOCTOR
                && dto.getStatus() != Visit.VisitStatus.MISSED) {

            if ("gps".equals(dto.getLocationMethod())) {
                if (dto.getLatitude() == null || dto.getLongitude() == null) {
                    throw new IllegalArgumentException(
                            "GPS location data is required for GPS-based verification");
                }

                // Save doctor location if missing, else validate distance
                if (doctor.getLatitude() == null || doctor.getLongitude() == null) {
                    doctor.setLatitude(dto.getLatitude());
                    doctor.setLongitude(dto.getLongitude());
                    doctorRepository.save(doctor);
                } else {
                    double distance = GeoUtil.distanceInMeters(
                            Double.parseDouble(doctor.getLatitude()),
                            Double.parseDouble(doctor.getLongitude()),
                            Double.parseDouble(dto.getLatitude()),
                            Double.parseDouble(dto.getLongitude())
                    );
                    if (distance > 100) {
                        throw new IllegalStateException(
                                "You are not within 100 meters of the doctor location");
                    }
                }

                visit.setLatitude(dto.getLatitude());
                visit.setLongitude(dto.getLongitude());

            } else if ("photo".equals(dto.getLocationMethod())) {
                if (dto.getPhotoProof() == null || dto.getPhotoProof().isEmpty()) {
                    throw new IllegalArgumentException(
                            "Photo proof is required for photo-based verification");
                }
                if (!isValidPhotoFormat(dto.getPhotoProof())) {
                    throw new IllegalArgumentException(
                            "Invalid photo format. Please provide a valid JPEG/PNG image");
                }
                visit.setPhotoProof(dto.getPhotoProof());
                String photoUrl = savePhotoToStorage(
                        dto.getPhotoProof(), "manager-visit-proofs", dto.getVisitId());
                visit.setPhotoProofUrl(photoUrl);

            } else {
                throw new IllegalArgumentException(
                        "Please provide either GPS location or photo proof to mark the visit");
            }
        }

        // ── Rest of the existing logic ─────────────────────────────
        visit.setVisitDate(today);
        visit.setJoinedAt(LocalDateTime.now());
        visit.setStatus(dto.getStatus());
        visit.setManagerNotes(dto.getNotes());
        visit.setActivitiesPerformed(dto.getActivitiesPerformed());
        visit.setLocationMethod(dto.getLocationMethod());

        if (dto.getDetailedProductIds() != null && !dto.getDetailedProductIds().isEmpty()) {
            List<Product> products = productRepository.findAllById(dto.getDetailedProductIds());
            if (products.size() != dto.getDetailedProductIds().size()) {
                throw new EntityNotFoundException("One or more detailed products not found");
            }
            visit.getDetailedProducts().clear();
            visit.getDetailedProducts().addAll(products);
        } else {
            visit.getDetailedProducts().clear();
        }

        ManagerVisit savedVisit = managerVisitRepository.save(visit);
        return mapToDto(savedVisit);
    }

    @Transactional
    public ManagerVisitDto reMarkVisit(MarkVisitRequestDto dto) {

        ManagerVisit visit = managerVisitRepository.findById(dto.getVisitId())
                .orElseThrow(() -> new EntityNotFoundException("Visit not found"));

        // Only MISSED visits can be re-marked
        if (visit.getStatus() != Visit.VisitStatus.MISSED) {
            throw new IllegalStateException("Only missed visits can be re-marked");
        }

        // Re-marking allowed only to COMPLETED
        if (dto.getStatus() != Visit.VisitStatus.COMPLETED) {
            throw new IllegalStateException("Re-marked visit must be completed");
        }

        Doctor doctor = visit.getOriginalVisit().getDoctor();
        LocalDate visitDate = visit.getVisitDate();

        // Prevent duplicate completed visit for same doctor/day
        boolean alreadyCompleted = managerVisitRepository
                .existsByManagerIdAndDoctorIdAndVisitDateAndStatusAndIdNot(
                        visit.getManager().getId(),
                        doctor.getId(),
                        visitDate,
                        Visit.VisitStatus.COMPLETED,
                        visit.getId()
                );
        if (alreadyCompleted) {
            throw new IllegalStateException(
                    "Doctor already has a completed visit for this day");
        }

        // ── LOCATION VALIDATION (same as markVisit) ────────────────
        if (visit.getVisitType() == Visit.VisitType.DOCTOR) {
            if ("gps".equals(dto.getLocationMethod())) {
                if (dto.getLatitude() == null || dto.getLongitude() == null) {
                    throw new IllegalArgumentException(
                            "GPS location data is required for GPS-based verification");
                }
                if (doctor.getLatitude() != null && doctor.getLongitude() != null) {
                    double distance = GeoUtil.distanceInMeters(
                            Double.parseDouble(doctor.getLatitude()),
                            Double.parseDouble(doctor.getLongitude()),
                            Double.parseDouble(dto.getLatitude()),
                            Double.parseDouble(dto.getLongitude())
                    );
                    if (distance > 100) {
                        throw new IllegalStateException(
                                "You are not within 100 meters of the doctor location");
                    }
                } else {
                    doctor.setLatitude(dto.getLatitude());
                    doctor.setLongitude(dto.getLongitude());
                    doctorRepository.save(doctor);
                }
                visit.setLatitude(dto.getLatitude());
                visit.setLongitude(dto.getLongitude());

            } else if ("photo".equals(dto.getLocationMethod())) {
                if (dto.getPhotoProof() == null || dto.getPhotoProof().isEmpty()) {
                    throw new IllegalArgumentException(
                            "Photo proof is required for photo-based verification");
                }
                if (!isValidPhotoFormat(dto.getPhotoProof())) {
                    throw new IllegalArgumentException(
                            "Invalid photo format. Please provide a valid JPEG/PNG image");
                }
                visit.setPhotoProof(dto.getPhotoProof());
                String photoUrl = savePhotoToStorage(
                        dto.getPhotoProof(), "manager-visit-proofs", dto.getVisitId());
                visit.setPhotoProofUrl(photoUrl);

            } else {
                throw new IllegalArgumentException(
                        "Please provide either GPS location or photo proof to remark the visit");
            }
        }

        // Update fields
        visit.setStatus(Visit.VisitStatus.COMPLETED);
        visit.setVisitDate(LocalDate.now());
        visit.setJoinedAt(LocalDateTime.now());
        visit.setManagerNotes(dto.getNotes());
        visit.setActivitiesPerformed(dto.getActivitiesPerformed());
        visit.setLocationMethod(dto.getLocationMethod());

        if (dto.getDetailedProductIds() != null && !dto.getDetailedProductIds().isEmpty()) {
            List<Product> products = productRepository.findAllById(dto.getDetailedProductIds());
            if (products.size() != dto.getDetailedProductIds().size()) {
                throw new EntityNotFoundException("One or more detailed products not found");
            }
            visit.getDetailedProducts().clear();
            visit.getDetailedProducts().addAll(products);
        } else {
            visit.getDetailedProducts().clear();
        }

        ManagerVisit savedVisit = managerVisitRepository.save(visit);
        return mapToDto(savedVisit);
    }

    public ManagerVisitDto mapToDto(ManagerVisit visit) {
        return ManagerVisitDto.builder()
                .name(visit.getManager().getName())
                .time(visit.getScheduledDate() != null
                        ? visit.getScheduledDate().toLocalTime().toString()
                        : null)
                .type(visit.getVisitType().toString())
                .feName(visit.getFieldExecutive() != null
                        ? visit.getFieldExecutive().getName()
                        : "Unassigned")
                .scheduledDate(visit.getScheduledDate())
                .build();
    }


    public List<TodayScheduledVisitDto> getTodaysVisits(Long feId) {
        LocalDate today = LocalDate.now();

        LocalDateTime start = today.atStartOfDay();
        LocalDateTime end = today.plusDays(1).atStartOfDay();

        List<ManagerVisit> visits = managerVisitRepository.findTodaysVisitsByManager(
                start,
                end,
                feId
        );

        return visits.stream()
                .map(this::toTodayScheduledVisitDTO)
                .toList();
    }

    public List<TodayScheduledVisitDto> getTodaysAndMissedVisits(Long feId) {
        LocalDate today = LocalDate.now();

        LocalDateTime start = today.atStartOfDay();
        LocalDateTime end = today.plusDays(1).atStartOfDay();
        LocalDateTime monthStart = today.withDayOfMonth(1).atStartOfDay();

        List<ManagerVisit> visits = managerVisitRepository.findTodaysAndMissedVisitsByManager(
                start,
                end,
                monthStart,
                feId
        );

        return visits.stream()
                .map(this::toTodayScheduledVisitDTO)
                .toList();
    }


    public List<TodayScheduledVisitDto> getTodaysVisitsScheduledOnly(Long managerId) {
        LocalDate today = LocalDate.now();

        List<ManagerVisit> visits = managerVisitRepository.findTodayScheduledVisitsByManager(
                today.atStartOfDay(),
                today.plusDays(1).atStartOfDay(),
                Visit.VisitStatus.SCHEDULED,
                managerId
        );

        return visits.stream()
                .map(this::toTodayScheduledVisitDTO)
                .toList();
    }

    private TodayScheduledVisitDto toTodayScheduledVisitDTO(ManagerVisit mv) {

        FieldExecutive fe = mv.getFieldExecutive();
        Doctor originalDoctor = mv.getOriginalVisit() != null ? mv.getOriginalVisit().getDoctor() : null;

        return TodayScheduledVisitDto.builder()
                .visitId(mv.getId())
                .visitType(mv.getVisitType())
                .visitDate(mv.getVisitDate())
                .status(String.valueOf(mv.getStatus()))
                .latitude(null)
                .longitude(null)
                .locationMethod(null)
                .photoProofUrl(null)

                .detailedProducts(
                        mv.getDetailedProducts() != null
                                ? mv.getDetailedProducts().stream()
                                .map(p -> new ProductSummaryDto(p.getId(), p.getName()))
                                .toList()
                                : List.of()
                )

                // Doctor snapshot fields
                .doctorId(mv.getDoctorId())
                .doctorName(mv.getDoctorName())
                .designation(mv.getDoctorDesignation()) // designation not stored in ManagerVisit
                .category(mv.getDoctorCategory() != null ? mv.getDoctorCategory().name() : null)
                .practiceType(originalDoctor != null && originalDoctor.getPracticeType() != null
                        ? originalDoctor.getPracticeType().toString()
                        : null) // practiceType not stored in ManagerVisit
                .hospital(mv.getHospitalName())

                // Pharmacy fields (not applicable in ManagerVisit snapshots)
                .pharmacyId(null)
                .pharmacyName(null)
                .contactPerson(null)
                .contactNumber(null)

                // Field Executive fields
                .fieldExecutiveId(fe != null ? fe.getId() : null)
                .fieldExecutiveName(fe != null ? fe.getName() : null)

                // Sequence fields (will be set later)
                .visitSequence(null)
                .sequenceLabel(null)
                .requiredVisits(null)
                .visitProgress(null)
                .isMinimumMet(false)
                .requirementStatus(null)
                .build();
    }

    public List<CompletedVisitDto> getCompletedVisits(Long managerId) {

        LocalDate startOfMonth = LocalDate.now().withDayOfMonth(1);
        LocalDate endOfMonth = startOfMonth.withDayOfMonth(startOfMonth.lengthOfMonth());

        return managerVisitRepository
                .findAllCompletedManagerVisits(managerId, startOfMonth, endOfMonth)
                .stream()
                .map(this::mapToCompletedVisitDto)
                .toList();
    }

    public List<CompletedVisitDto> getMissedVisits(Long fieldExecutiveId) {

        LocalDate startOfMonth = LocalDate.now().withDayOfMonth(1);
        LocalDate endOfMonth = startOfMonth.withDayOfMonth(startOfMonth.lengthOfMonth());

        return managerVisitRepository
                .findAllMissedManagerVisits(fieldExecutiveId, startOfMonth, endOfMonth)
                .stream()
                .map(this::mapToCompletedVisitDto)
                .toList();
    }


    public List<CompletedVisitDto> getAllMissedVisits() {

        LocalDate startOfMonth = LocalDate.now().withDayOfMonth(1);
        LocalDate endOfMonth = startOfMonth.withDayOfMonth(startOfMonth.lengthOfMonth());

        return managerVisitRepository
                .findAllMissedManagerVisits(startOfMonth, endOfMonth)
                .stream()
                .map(this::mapToCompletedVisitDto)
                .toList();
    }


    private CompletedVisitDto mapToCompletedVisitDto(ManagerVisit v) {

        CompletedVisitDto.CompletedVisitDtoBuilder builder =
                CompletedVisitDto.builder()
                        .visitId(v.getId())
                        .visitType(v.getVisitType())
                        .status(v.getStatus())
                        .visitDate(v.getVisitDate())
                        .weekNumber(v.getWeekNumber())
                        .dayOfWeek(v.getDayOfWeek())
                        .actualVisitTime(v.getJoinedAt())
                        .location("")
                        .feName(v.getFieldExecutive()!=null ? v.getFieldExecutive().getName() : "")
                        .feEmpCode(v.getFieldExecutive()!=null ? v.getFieldExecutive().getEmployeeCode() : "")
                        .feId(v.getFieldExecutive()!=null ? v.getFieldExecutive().getId() : 0)
                        .managerName(v.getManager().getName())
                        .managerEmpCode(v.getManager().getEmployeeCode())
                        .userRole("MANAGER")
                        .detailedProducts(
                                v.getDetailedProducts() != null
                                        ? v.getDetailedProducts().stream()
                                        .map(p -> new ProductSummaryDto(p.getId(), p.getName()))
                                        .toList()
                                        : List.of()
                        )
                        .notes(v.getManagerNotes());

        // 🔁 Doctor mapping with fallback
        if (v.getOriginalVisit() != null && v.getOriginalVisit().getDoctor() != null) {
            builder.doctor(mapDoctor(v.getOriginalVisit().getDoctor()));
        } else {
            Doctor doc = doctorRepository.findById(v.getDoctorId()).orElseThrow(()-> new EntityNotFoundException("Doctor not found"));
            builder.doctor(
                    mapDoctor(doc)
            );
        }

        return builder.build();
    }


    private DoctorDetailsDto mapDoctor(Doctor d) {
        return DoctorDetailsDto.builder()
                .id(d.getId())
                .name(d.getName())
                .category(d.getCategory())
                .practiceType(d.getPracticeType())
                .designation(d.getDesignation())
                .hospitalName(d.getHospitalName())
                .location(d.getLocation())
                .contactNumber(d.getContactNumber())
                .doctorCode(d.getDoctorCode())
                .latitude(d.getLatitude())
                .longitude(d.getLongitude())
                .active(d.isActive())
                .build();
    }

    private boolean isValidPhotoFormat(String photoProof) {
        if (photoProof == null || photoProof.isEmpty()) return false;
        return photoProof.startsWith("data:image/jpeg;base64,")
                || photoProof.startsWith("data:image/jpg;base64,")
                || photoProof.startsWith("data:image/png;base64,");
    }

    private String savePhotoToStorage(String base64Photo, String folder, Long visitId) {
        try {
            String base64Data = base64Photo;
            String fileExtension = "jpg";

            if (base64Photo.contains(",")) {
                String[] parts = base64Photo.split(",");
                String mimeType = parts[0];
                base64Data = parts[1];
                if (mimeType.contains("jpeg") || mimeType.contains("jpg")) fileExtension = "jpg";
                else if (mimeType.contains("png")) fileExtension = "png";
            }

            byte[] imageBytes = java.util.Base64.getDecoder().decode(base64Data);
            MultipartFile multipartFile =
                    new Base64MultipartFile(imageBytes, visitId + "_manager_photo." + fileExtension);
            return fileStorageService.storeFile(multipartFile, folder);
        } catch (Exception e) {
            throw new RuntimeException("Failed to save manager photo proof", e);
        }
    }


    @Transactional
    public ManagerVisitDto createAndMarkUnscheduledVisit(
            CreateUnscheduledManagerVisitRequest dto
    ) {

        Manager manager = managerRepository.findById(dto.getManagerId())
                .orElseThrow(() -> new EntityNotFoundException("Manager not found"));

//        FieldExecutive fe = fieldExecutiveRepository.findById(dto.getFieldExecutiveId())
//                .orElseThrow(() -> new EntityNotFoundException("FE not found"));

        Doctor doctor = doctorRepository.findById(dto.getDoctorId())
                .orElseThrow(() -> new EntityNotFoundException("Doctor not found"));

        LocalDateTime now = LocalDateTime.now();

        // Rule: only ONE completed visit per doctor per day (manager)
        boolean alreadyCompleted =
                managerVisitRepository
                        .existsByManagerIdAndDoctorIdAndVisitDateAndStatus(
                                manager.getId(),
                                doctor.getId(),
                                now.toLocalDate(),
                                Visit.VisitStatus.COMPLETED
                        );

        if (alreadyCompleted) {
            throw new IllegalStateException(
                    "Doctor already has a completed visit for today"
            );
        }

        ManagerVisit visit = ManagerVisit.builder()
                .manager(manager)
//                .fieldExecutive(fe)

                // Unscheduled
                .unscheduled(true)
                .originalVisit(null)

                // Snapshot
                .visitDate(now.toLocalDate())
                .weekNumber(now.getDayOfYear() / 7 + 1) // optional
                .dayOfWeek(now.getDayOfWeek().getValue())
                .scheduledDate(now)

                .visitType(Visit.VisitType.DOCTOR)
                .status(Visit.VisitStatus.COMPLETED)

                .doctorId(doctor.getId())
                .doctorName(doctor.getName())
                .doctorCategory(doctor.getCategory())
                .hospitalName(doctor.getHospitalName())

                // Manager data
                .joinedAt(now)
                .managerNotes(dto.getNotes())
                .activitiesPerformed(dto.getActivitiesPerformed())

                .build();

        ManagerVisit saved = managerVisitRepository.save(visit);
        return mapToDto(saved);
    }

    @Transactional(readOnly = true)
    public VisitComplianceResponse getManagerVisitCompliance(
            Long managerId,
            String weekFilter
    ) {

        LocalDate now = LocalDate.now();
        LocalDate firstDayOfMonth = now.withDayOfMonth(1);
        LocalDate lastDayOfMonth = now.withDayOfMonth(now.lengthOfMonth());

        LocalDateTime startOfMonth = firstDayOfMonth.atStartOfDay();
        LocalDateTime endOfMonth = lastDayOfMonth.atTime(LocalTime.MAX);

        Integer weekNumber = null;
        if (!"all".equalsIgnoreCase(weekFilter) && weekFilter.startsWith("week")) {
            weekNumber = Integer.parseInt(weekFilter.replace("week", ""));
        }

        List<ManagerVisit> visits =
                managerVisitRepository.findManagerComplianceRecords(
                        managerId,
                        weekNumber,
                        startOfMonth,
                        endOfMonth
                );

        List<ComplianceRecordDto> records = visits.stream()
                .map(this::convertToManagerComplianceRecordDto)
                .toList();

        ComplianceStatsDto stats =
                calculateManagerComplianceStats(visits);

        int totalWeeks = calculateWeeksInMonth(now);

        return VisitComplianceResponse.builder()
                .stats(stats)
                .records(records)
                .totalWeeks(totalWeeks)
                .build();
    }


    private ComplianceStatsDto calculateManagerComplianceStats(
            List<ManagerVisit> visits
    ) {
        int scheduled = visits.size();

        int completed = (int) visits.stream()
                .filter(v -> v.getStatus() == Visit.VisitStatus.COMPLETED)
                .count();

        int missed = (int) visits.stream()
                .filter(v -> v.getStatus() == Visit.VisitStatus.MISSED)
                .count();

        int complianceRate =
                scheduled > 0
                        ? Math.round((completed * 100) / scheduled)
                        : 0;

        return ComplianceStatsDto.builder()
                .scheduled(scheduled)
                .completed(completed)
                .missed(missed)
                .complianceRate(complianceRate)
                .doctorVisits(scheduled)
                .doctorCompleted(completed)
                .pharmacistVisits(0)
                .pharmacistCompleted(0)
                .build();
    }


    private ComplianceRecordDto convertToManagerComplianceRecordDto(
            ManagerVisit visit
    ) {
        return ComplianceRecordDto.builder()
                .id(String.valueOf(visit.getId()))
                .name(visit.getDoctorName())
                .category(
                        visit.getDoctorCategory() != null
                                ? visit.getDoctorCategory().name()
                                : "N/A"
                )
                .scheduledDate(
                        visit.getScheduledDate() != null
                                ? visit.getScheduledDate().toLocalDate()
                                : visit.getVisitDate()
                )
                .status(visit.getStatus().name().toLowerCase())
                .week(visit.getWeekNumber())
                .visitType("doctor")
                .reason(null) // manager visits don't have missed reason
                .build();
    }

    private int calculateWeeksInMonth(LocalDate date) {
        LocalDate firstDay = date.withDayOfMonth(1);
        LocalDate lastDay = date.withDayOfMonth(date.lengthOfMonth());

        // Calculate week numbers (assuming ISO week definition)
        int firstWeek = firstDay.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
        int lastWeek = lastDay.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);

        if (firstWeek > lastWeek && lastDay.getYear() > firstDay.getYear()) {
            // Cross-year case
            lastWeek += 52;
        }

        return lastWeek - firstWeek + 1;
    }


    private String getMissedReason(Visit visit) {
        if (visit.getStatus() == Visit.VisitStatus.MISSED) {
            if (visit.getNotes() != null && !visit.getNotes().isEmpty()) {
                return visit.getNotes();
            }
            return "Not specified";
        }
        return null;
    }

    @Transactional(readOnly = true)
    public List<CompletedVisitDto> getVisitsForManagerWeekAndDay(
            Long managerId,
            Integer weekNumber,
            Integer dayOfWeek
    ) {

        LocalDate chosenDate = calculateVisitDate(weekNumber, dayOfWeek);
        System.out.println("CHOOSEN DATE---------------"+chosenDate.toString());

        return managerVisitRepository
                .findByManagerAndWeekAndDayForMonth(
                        managerId,
                        chosenDate
                )
                .stream()
                .map(this::mapToCompletedVisitDto)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<CompletedVisitDto> getCurrentMonthVisitsForManager(
            Long managerId,
            Integer weekNumber,
            Integer dayOfWeek
    ) {
        LocalDate choosedDate = calculateVisitDateCurrentMonth(weekNumber, dayOfWeek);

        return managerVisitRepository
                .findByManagerAndDate(
                        managerId,
                        choosedDate
                )
                .stream()
                .map(this::mapToCompletedVisitDto)
                .toList();
    }

    // Services for admin

    @Transactional
    public CompletedVisitDto markManagerVisitAsCompleted(Long managerVisitId) {

        ManagerVisit managerVisit = managerVisitRepository.findById(managerVisitId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "ManagerVisit not found with id: " + managerVisitId
                ));

        if (managerVisit.getStatus() == Visit.VisitStatus.COMPLETED) {
            throw new IllegalStateException("Manager visit already completed");
        }

        if (managerVisit.getStatus() == Visit.VisitStatus.REJECTED) {
            throw new IllegalStateException("Rejected visit cannot be completed");
        }

        managerVisit.setStatus(Visit.VisitStatus.COMPLETED);
        managerVisit.setManagerNotes("Visit marked as completed by admin");
        ManagerVisit updatedVisit = managerVisitRepository.save(managerVisit);
        return mapToCompletedVisitDto(updatedVisit);
    }

    @Transactional
    public VisitReportDto getManagerVisitReport(Long managerId, LocalDate from, LocalDate to,
                                                String status, String category, String docType){
        VisitExcelExportRequest request = VisitExcelExportRequest.builder()
                .startDate(from)
                .endDate(to)
                .managerId(managerId)
                .visitStatus(status.equals("all") ? null : Visit.VisitStatus.valueOf(status))
                .category(category.equals("all") ? null : Doctor.Category.valueOf(category))
                .docType(docType.equals("all") ? null : Doctor.PracticeType.valueOf(docType))
                .build();

        Specification<ManagerVisit> spec = buildSpecification(request);
        List<ManagerVisit> fetchedVisits = managerVisitRepository.findAll(spec);

        List<TodayScheduledVisitDto> mappedVisits = fetchedVisits.stream()
                .map(this::toTodayScheduledVisitDTO)
                .toList();

        long completedCount = fetchedVisits.stream()
                .filter(v -> v.getStatus() == Visit.VisitStatus.COMPLETED)
                .count();

        long missedCount = fetchedVisits.stream()
                .filter(v -> v.getStatus() == Visit.VisitStatus.MISSED)
                .count();

        long pendingCount = fetchedVisits.stream()
                .filter(v -> v.getStatus() == Visit.VisitStatus.SCHEDULED)
                .count();

        return VisitReportDto.builder()
                .completedVisitCount(completedCount)
                .missedVisitCount(missedCount)
                .pendingVisitCount(pendingCount)
                .visits(mappedVisits)
                .build();

    }

    private Specification<ManagerVisit> buildSpecification(VisitExcelExportRequest request) {
        return (root, query, criteriaBuilder) -> {
            List<Predicate> predicates = new ArrayList<>();

            // Date range filter (required)
            if (request.getStartDate() != null && request.getEndDate() != null) {
                predicates.add(criteriaBuilder.between(
                        root.get("visitDate"),
                        request.getStartDate(),
                        request.getEndDate()
                ));
            } else if (request.getStartDate() != null) {
                predicates.add(criteriaBuilder.greaterThanOrEqualTo(
                        root.get("visitDate"),
                        request.getStartDate()
                ));
            } else if (request.getEndDate() != null) {
                predicates.add(criteriaBuilder.lessThanOrEqualTo(
                        root.get("visitDate"),
                        request.getEndDate()
                ));
            }

            // Manager filter (optional)
            if (request.getManagerId() != null) {
                predicates.add(criteriaBuilder.equal(
                        root.get("manager").get("id"),
                        request.getManagerId()
                ));
            }

            // Status filter (optional)
            if (request.getVisitStatus() != null) {
                predicates.add(criteriaBuilder.equal(
                        root.get("status"),
                        request.getVisitStatus()
                ));
            }

            if (request.getCategory() != null) {
                predicates.add(criteriaBuilder.equal(
                        root.get("doctorCategory"),
                        request.getCategory()
                ));
            }

            if (request.getDocType() != null) {
                predicates.add(criteriaBuilder.equal(
                        root.get("originalVisit").get("doctor").get("practiceType"),
                        request.getDocType()
                ));
            }

            return criteriaBuilder.and(predicates.toArray(new Predicate[0]));
        };
    }

    public ManagerVisitSummaryResponseDto getManagerVisitSummary(
            Long managerId,
            LocalDate from,
            LocalDate to
    ) {

        LocalDateTime fromDateTime = from.atStartOfDay();
        LocalDateTime toDateTime = to.atTime(23, 59, 59);

        return managerVisitRepository.getManagerVisitSummary(managerId, fromDateTime, toDateTime)
                .map(projection -> new ManagerVisitSummaryResponseDto(
                        getValueOrDefault(projection.getCompletedVisitCount()),
                        getValueOrDefault(projection.getMissedVisitCount()),
                        getValueOrDefault(projection.getCompletedDoctorVisitCount()),
                        getValueOrDefault(projection.getMissedDoctorVisitCount()),
                        getValueOrDefault(projection.getCompletedAPlusVisits()),
                        getValueOrDefault(projection.getMissedAPlusVisits()),
                        getValueOrDefault(projection.getCompletedAVisits()),
                        getValueOrDefault(projection.getMissedAVisits()),
                        getValueOrDefault(projection.getCompletedBVisits()),
                        getValueOrDefault(projection.getMissedBVisits())
                ))
                .orElse(new ManagerVisitSummaryResponseDto(0, 0,
                        0, 0,
                        0, 0,
                        0, 0,
                        0, 0));
    }

    private long getValueOrDefault(Long value) {
        return value != null ? value : 0L;
    }


    @Transactional
    public ManagerVisitDto changeStatus(Long visitId, String status){
        ManagerVisit visit = managerVisitRepository.findById(visitId)
                .orElseThrow(() -> new EntityNotFoundException("Visit not found"));
        visit.setStatus(Visit.VisitStatus.valueOf(status));
        return mapToDto(managerVisitRepository.save(visit));

    }

    /* ============================================================
   FE Change Request — CREATE
   ============================================================ */
    @Transactional
    public ManagerFeRequestResponseDto requestNewFieldExecutive(
            RequestNewManagerFeDto dto
    ) {
        Manager manager = managerRepository.findById(dto.getManagerId())
                .orElseThrow(() -> new EntityNotFoundException("Manager not found"));

        FieldExecutive requestedFe = fieldExecutiveRepository
                .findById(dto.getRequestedFieldExecutiveId())
                .orElseThrow(() -> new EntityNotFoundException(
                        "Requested field executive not found"));

        if (dto.getWeekNumber() == null || dto.getDayOfWeek() == null) {
            throw new IllegalArgumentException("Week and day are required");
        }

        LocalDate targetDate = DateUtil.calculateVisitDateCurrentMonth(
                dto.getWeekNumber(),
                dto.getDayOfWeek()
        );

        boolean duplicate = managerFeRequestRepository.existsPendingRequest(
                dto.getManagerId(),
                dto.getRequestedFieldExecutiveId(),
                targetDate
        );

        if (duplicate) {
            throw new IllegalStateException(
                    "A pending request already exists for this FE on " + targetDate);
        }

        FieldExecutive currentFe = null;
        if (dto.getCurrentFieldExecutiveId() != null) {
            currentFe = fieldExecutiveRepository
                    .findById(dto.getCurrentFieldExecutiveId())
                    .orElse(null);
        }

        ManagerFieldExecutiveRequest request = ManagerFieldExecutiveRequest.builder()
                .manager(manager)
                .requestedFieldExecutive(requestedFe)
                .currentFieldExecutive(currentFe)
                .weekNumber(dto.getWeekNumber())
                .dayOfWeek(dto.getDayOfWeek())
                .targetDate(targetDate)
                .reason(dto.getReason())
                .status(ManagerFieldExecutiveRequest.RequestStatus.PENDING)
                .build();

        // TODO: notify admin

        return ManagerFeRequestResponseDto.fromEntity(
                managerFeRequestRepository.save(request));
    }

    /* ============================================================
       FE Change Request — READ
       ============================================================ */
    @Transactional(readOnly = true)
    public List<ManagerFeRequestResponseDto> getRequestsForManager(Long managerId) {
        return managerFeRequestRepository
                .findByManagerIdOrderByCreatedAtDesc(managerId)
                .stream()
                .map(ManagerFeRequestResponseDto::fromEntity)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<ManagerFeRequestResponseDto> getAllPendingRequests() {
        return managerFeRequestRepository
                .findByStatusOrderByCreatedAtAsc(
                        ManagerFieldExecutiveRequest.RequestStatus.PENDING)
                .stream()
                .map(ManagerFeRequestResponseDto::fromEntity)
                .toList();
    }

    /* ============================================================
       FE Change Request — APPROVE
       ============================================================ */
    @Transactional
    public ManagerFeRequestResponseDto approveRequest(
            ApproveRejectFeRequestDto dto
    ) {
        ManagerFieldExecutiveRequest request = managerFeRequestRepository
                .findById(dto.getRequestId())
                .orElseThrow(() -> new EntityNotFoundException("Request not found"));

        if (request.getStatus() != ManagerFieldExecutiveRequest.RequestStatus.PENDING) {
            throw new IllegalStateException("Only pending requests can be approved");
        }

        Admin admin = adminRepository.findById(dto.getAdminId())
                .orElseThrow(() -> new EntityNotFoundException("Admin not found"));

        Long managerId = request.getManager().getId();
        LocalDate targetDate = request.getTargetDate();

        /* 1. Unassign existing visits for this slot */
        List<ManagerVisit> existing = managerVisitRepository
                .findByManagerIdAndVisitDate(managerId, targetDate);

        for (ManagerVisit mv : existing) {
            Visit originalVisit = mv.getOriginalVisit();
            if (originalVisit != null) {
                originalVisit.setManagerVisit(null);
            }
        }
        managerVisitRepository.deleteAll(existing);

        /* 2. Assign new FE's visits */
        List<Visit> newVisits = visitRepository.findEligibleManagerVisits(
                request.getRequestedFieldExecutive().getId(),
                targetDate
        );

        if (newVisits.isEmpty()) {
            throw new IllegalStateException(
                    "No A+ or A visits found for the requested FE on " + targetDate
                            + ". Cannot approve request.");
        }

        FieldExecutive newFe = request.getRequestedFieldExecutive();

        for (Visit visit : newVisits) {
            if (visit.getManagerVisit() != null) {
                continue; // already assigned to another manager
            }

            ManagerVisit mv = ManagerVisit.builder()
                    .manager(request.getManager())
                    .fieldExecutive(newFe)
                    .originalVisit(visit)
                    .visitDate(visit.getVisitDate())
                    .weekNumber(visit.getWeekNumber())
                    .dayOfWeek(visit.getDayOfWeek())
                    .visitType(visit.getVisitType())
                    .status(visit.getStatus())
                    .scheduledDate(visit.getScheduledDate())
                    .doctorId(visit.getDoctor().getId())
                    .doctorName(visit.getDoctor().getName())
                    .doctorDesignation(visit.getDoctor().getDesignation())
                    .doctorCategory(visit.getDoctor().getCategory())
                    .hospitalName(visit.getDoctor().getHospitalName())
                    .build();

            managerVisitRepository.save(mv);
            visit.setManagerVisit(mv);
        }

        /* 3. Mark approved */
        request.setStatus(ManagerFieldExecutiveRequest.RequestStatus.APPROVED);
        request.setReviewedBy(admin);
        request.setReviewedAt(LocalDateTime.now());
        if (dto.getAdminRemarks() != null) {
            request.setAdminRemarks(dto.getAdminRemarks());
        }

        return ManagerFeRequestResponseDto.fromEntity(
                managerFeRequestRepository.save(request));
    }

    /* ============================================================
       FE Change Request — REJECT
       ============================================================ */
    @Transactional
    public ManagerFeRequestResponseDto rejectRequest(
            ApproveRejectFeRequestDto dto
    ) {
        ManagerFieldExecutiveRequest request = managerFeRequestRepository
                .findById(dto.getRequestId())
                .orElseThrow(() -> new EntityNotFoundException("Request not found"));

        if (request.getStatus() != ManagerFieldExecutiveRequest.RequestStatus.PENDING) {
            throw new IllegalStateException("Only pending requests can be rejected");
        }

        Admin admin = adminRepository.findById(dto.getAdminId())
                .orElseThrow(() -> new EntityNotFoundException("Admin not found"));

        request.setStatus(ManagerFieldExecutiveRequest.RequestStatus.REJECTED);
        request.setReviewedBy(admin);
        request.setReviewedAt(LocalDateTime.now());
        request.setAdminRemarks(dto.getAdminRemarks());

        return ManagerFeRequestResponseDto.fromEntity(
                managerFeRequestRepository.save(request));
    }

    /* ============================================================
       FE Change Request — CANCEL (by manager)
       ============================================================ */
    @Transactional
    public ManagerFeRequestResponseDto cancelRequest(Long requestId, Long managerId) {
        ManagerFieldExecutiveRequest request = managerFeRequestRepository
                .findById(requestId)
                .orElseThrow(() -> new EntityNotFoundException("Request not found"));

        if (!request.getManager().getId().equals(managerId)) {
            throw new IllegalStateException("Not authorized to cancel this request");
        }

        if (request.getStatus() != ManagerFieldExecutiveRequest.RequestStatus.PENDING) {
            throw new IllegalStateException("Only pending requests can be cancelled");
        }

        request.setStatus(ManagerFieldExecutiveRequest.RequestStatus.CANCELLED);
        return ManagerFeRequestResponseDto.fromEntity(
                managerFeRequestRepository.save(request));
    }


}
