package com.instantsolutions.larimarpharma.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(
        name = "manager_visits",
        uniqueConstraints = {
                @UniqueConstraint(columnNames = {"manager_id", "original_visit_id"})
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ManagerVisit {


    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /* ===== OWNERS ===== */

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "manager_id", nullable = false)
    private Manager manager;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "field_executive_id", nullable = true)
    private FieldExecutive fieldExecutive;

    /* ===== LINK TO ORIGINAL VISIT ===== */

    @OneToOne(fetch = FetchType.LAZY, optional = true)
    @JoinColumn(
            name = "original_visit_id",
            unique = true,
            nullable = true
    )
    private Visit originalVisit;

    @OneToMany(
            mappedBy = "managerVisit",
            cascade = CascadeType.ALL,
            orphanRemoval = true
    )
    @Builder.Default
    private List<SlotChangeRequest> slotChangeRequests = new ArrayList<>();



    @Column(nullable = false)
    @Builder.Default
    private boolean unscheduled = false;

    /* ===== REPLICATED VISIT DATA ===== */

    @ElementCollection
    @CollectionTable(name = "manager_visit_activities", joinColumns = @JoinColumn(name = "visit_id"))
    @Column(name = "activity")
    @Builder.Default
    private List<String> activitiesPerformed = List.of();

    private LocalDate visitDate;
    private Integer weekNumber;
    private Integer dayOfWeek;
    @Column(name = "scheduled_date", nullable = false)
    private LocalDateTime scheduledDate;
    @Enumerated(EnumType.STRING)
    private Visit.VisitType visitType;

    @Enumerated(EnumType.STRING)
    private Visit.VisitStatus status;

    /* Doctor snapshot */
    private Long doctorId;
    private String doctorName;
    private String doctorDesignation;

    @Enumerated(EnumType.STRING)
    private Doctor.Category doctorCategory;

    private String hospitalName;

    // Product relationship
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id", nullable = true)
    private Product product;

    @ManyToMany(fetch = FetchType.LAZY)
    @JoinTable(
            name = "mgr_visit_detailed_products",
            joinColumns = @JoinColumn(name = "visit_id"),
            inverseJoinColumns = @JoinColumn(name = "product_id")
    )
    @Builder.Default
    private List<Product> detailedProducts = new ArrayList<>();

    /* ===== MANAGER-SPECIFIC DATA ===== */

    private LocalDateTime joinedAt;
//    private LocalDateTime assignedAt;

    private String managerNotes;

    @Column(updatable = false)
    private LocalDateTime createdAt;

    /* ===== Audit / Location ===== */

    @Column(name = "latitude")
    private String latitude;

    @Column(name = "longitude")
    private String longitude;

    @Column(name = "photo_proof", columnDefinition = "LONGTEXT")
    private String photoProof;        // base64 payload

    @Column(name = "photo_proof_url")
    private String photoProofUrl;     // stored file URL

    @Column(name = "location_method")
    private String locationMethod;    // "gps" or "photo"

    @PrePersist
    void onCreate() {
        createdAt = LocalDateTime.now();
        joinedAt = LocalDateTime.now();
    }
}
