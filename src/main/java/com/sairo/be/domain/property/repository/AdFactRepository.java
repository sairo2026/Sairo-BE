package com.sairo.be.domain.property.repository;

import com.sairo.be.domain.property.dto.response.AdResponses.AdProfileView;
import com.sairo.be.domain.property.entity.AdTypes.AdApprovalKind;
import com.sairo.be.domain.property.entity.AdTypes.AdDirection;
import com.sairo.be.domain.property.entity.AdTypes.AdDirectionBasis;
import com.sairo.be.domain.property.entity.AdTypes.AdFloorBand;
import com.sairo.be.domain.property.entity.AdTypes.AdKind;
import com.sairo.be.domain.property.entity.AdTypes.AdMaintenanceItem;
import com.sairo.be.domain.property.entity.AdTypes.AdMaintenanceType;
import com.sairo.be.domain.property.entity.AdTypes.AdRegistryNote;
import com.sairo.be.domain.property.entity.DealType;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Profile("!migrate")
@Repository
public class AdFactRepository {

  private static final TypeReference<EnumMap<AdMaintenanceItem, Long>> ITEMS =
      new TypeReference<>() {};
  private static final int PERSON_LIMIT = 100;

  public record OfficeFacts(
      String name,
      String address,
      String licenseNumber,
      String representativeName,
      String registeredPhone) {}

  public record PropertyFacts(
      Long id,
      Long officeId,
      String name,
      String address,
      String addressDetail,
      String memo,
      String categoryCode,
      boolean active,
      boolean archived,
      Long managingMembershipId,
      BigDecimal exclusiveAreaSqm,
      BigDecimal landAreaSqm,
      LocalDate moveInDate,
      boolean moveInNegotiable,
      Long maintenanceFeeAmount) {}

  public record OfferFacts(
      DealType dealType, Long salePrice, Long depositAmount, Long monthlyRentAmount) {}

  public record StoredProfile(AdProfileView view, long version) {}

  public record AdFacts(
      OfficeFacts office,
      PropertyFacts property,
      List<OfferFacts> offers,
      StoredProfile profile,
      List<String> privateNames) {}

  private final JdbcClient jdbcClient;
  private final ObjectMapper objectMapper;

  public AdFactRepository(JdbcClient jdbcClient, ObjectMapper objectMapper) {
    this.jdbcClient = jdbcClient;
    this.objectMapper = objectMapper;
  }

  public Optional<AdFacts> find(Long officeId, Long propertyId) {
    record Base(OfficeFacts office, PropertyFacts property) {}
    return jdbcClient
        .sql(
            "SELECT o.name AS office_name, o.address AS office_address,"
                + " o.real_estate_license_number, o.representative_name, ac.registered_phone,"
                + " p.id, p.office_id, p.name, p.address, p.address_detail, p.memo, c.code,"
                + " p.registration_stage, p.deleted_at, p.managing_membership_id,"
                + " p.exclusive_area_sqm, p.land_area_sqm, p.move_in_date, p.move_in_negotiable,"
                + " p.maintenance_fee_amount FROM property p JOIN office o ON o.id = p.office_id"
                + " JOIN property_category c ON c.id = p.category_id LEFT JOIN ad_contact ac ON"
                + " ac.office_id = o.id WHERE p.id = :id AND p.office_id = :office")
        .param("id", propertyId)
        .param("office", officeId)
        .query(
            (rs, rowNum) ->
                new Base(
                    new OfficeFacts(
                        rs.getString("office_name"),
                        rs.getString("office_address"),
                        rs.getString("real_estate_license_number"),
                        rs.getString("representative_name"),
                        rs.getString("registered_phone")),
                    new PropertyFacts(
                        rs.getLong("id"),
                        rs.getLong("office_id"),
                        rs.getString("name"),
                        rs.getString("address"),
                        rs.getString("address_detail"),
                        rs.getString("memo"),
                        rs.getString("code"),
                        "ACTIVE".equals(rs.getString("registration_stage")),
                        rs.getTimestamp("deleted_at") != null,
                        rs.getObject("managing_membership_id", Long.class),
                        rs.getBigDecimal("exclusive_area_sqm"),
                        rs.getBigDecimal("land_area_sqm"),
                        rs.getObject("move_in_date", LocalDate.class),
                        rs.getBoolean("move_in_negotiable"),
                        rs.getObject("maintenance_fee_amount", Long.class))))
        .optional()
        .map(
            base ->
                new AdFacts(
                    base.office(),
                    base.property(),
                    offers(propertyId),
                    profile(officeId, propertyId).orElse(null),
                    privateNames(officeId, propertyId)));
  }

  private List<OfferFacts> offers(Long propertyId) {
    return jdbcClient
        .sql(
            "SELECT deal_type, sale_price, deposit_amount, monthly_rent_amount FROM property_offer"
                + " WHERE property_id = :id AND status IN ('AVAILABLE', 'NEGOTIATING')"
                + " ORDER BY id")
        .param("id", propertyId)
        .query(
            (rs, rowNum) ->
                new OfferFacts(
                    DealType.valueOf(rs.getString(1)),
                    rs.getObject(2, Long.class),
                    rs.getObject(3, Long.class),
                    rs.getObject(4, Long.class)))
        .list();
  }

  private List<String> privateNames(Long officeId, Long propertyId) {
    return jdbcClient
        .sql(
            "SELECT DISTINCT c.name FROM property_owner_occupant o JOIN customer c ON c.id ="
                + " o.customer_id WHERE o.property_id = :id AND o.office_id = :office"
                + " ORDER BY c.name LIMIT :limit")
        .param("id", propertyId)
        .param("office", officeId)
        .param("limit", PERSON_LIMIT)
        .query(String.class)
        .list();
  }

  public Optional<StoredProfile> profile(Long officeId, Long propertyId) {
    return jdbcClient
        .sql("SELECT * FROM property_ad_profile WHERE property_id = :id AND office_id = :office")
        .param("id", propertyId)
        .param("office", officeId)
        .query((rs, rowNum) -> new StoredProfile(profile(rs), rs.getLong("version")))
        .optional();
  }

  private AdProfileView profile(ResultSet rs) throws SQLException {
    return new AdProfileView(
        AdKind.valueOf(rs.getString("kind")),
        rs.getString("headline"),
        rs.getString("body"),
        rs.getString("location"),
        rs.getBoolean("lot_hidden_by_client"),
        rs.getString("usage"),
        AdRegistryNote.valueOf(rs.getString("registry_note")),
        rs.getObject("floor", Integer.class),
        value(AdFloorBand.class, rs.getString("floor_band")),
        rs.getObject("total_floors", Integer.class),
        value(AdApprovalKind.class, rs.getString("approval_kind")),
        rs.getObject("approval_date", LocalDate.class),
        value(AdDirection.class, rs.getString("direction")),
        value(AdDirectionBasis.class, rs.getString("direction_basis")),
        rs.getObject("rooms", Integer.class),
        rs.getObject("bathrooms", Integer.class),
        rs.getBoolean("immediate_move_in"),
        rs.getObject("parking_total", Integer.class),
        rs.getBigDecimal("parking_per_household"),
        value(AdMaintenanceType.class, rs.getString("maintenance_type")),
        objectMapper.readValue(rs.getString("maintenance_items"), ITEMS),
        rs.getBoolean("maintenance_unverified"));
  }

  private static <E extends Enum<E>> E value(Class<E> type, String name) {
    return name == null ? null : Enum.valueOf(type, name);
  }

  public void saveProfile(
      Long officeId, Long propertyId, AdProfileView v, Long membershipId, Instant now) {
    Map<String, Object> params = new HashMap<>();
    params.put("id", propertyId);
    params.put("office", officeId);
    params.put("kind", v.kind().name());
    params.put("headline", v.headline());
    params.put("body", v.body());
    params.put("location", v.location());
    params.put("lotHidden", v.lotHiddenByClient());
    params.put("usage", v.usage());
    params.put("registry", v.registryNote().name());
    params.put("floor", v.floor());
    params.put("band", name(v.floorBand()));
    params.put("totalFloors", v.totalFloors());
    params.put("approvalKind", name(v.approvalKind()));
    params.put("approvalDate", v.approvalDate());
    params.put("direction", name(v.direction()));
    params.put("basis", name(v.directionBasis()));
    params.put("rooms", v.rooms());
    params.put("bathrooms", v.bathrooms());
    params.put("immediate", v.immediateMoveIn());
    params.put("parkingTotal", v.parkingTotal());
    params.put("parkingHousehold", v.parkingPerHousehold());
    params.put("maintenanceType", name(v.maintenanceType()));
    params.put("maintenanceItems", objectMapper.writeValueAsString(v.maintenanceItems()));
    params.put("unverified", v.maintenanceUnverified());
    params.put("member", membershipId);
    params.put("now", Timestamp.from(now));
    jdbcClient
        .sql(
            """
            INSERT INTO property_ad_profile AS a (property_id, office_id, kind, headline, body,
              location, lot_hidden_by_client, usage, registry_note, floor, floor_band,
              total_floors, approval_kind, approval_date, direction, direction_basis, rooms,
              bathrooms, immediate_move_in, parking_total, parking_per_household,
              maintenance_type, maintenance_items, maintenance_unverified,
              updated_by_membership_id, updated_at)
            VALUES (:id, :office, :kind, :headline, :body, :location, :lotHidden, :usage,
              :registry, :floor, :band, :totalFloors, :approvalKind, :approvalDate, :direction,
              :basis, :rooms, :bathrooms, :immediate, :parkingTotal, :parkingHousehold,
              :maintenanceType, CAST(:maintenanceItems AS jsonb), :unverified, :member, :now)
            ON CONFLICT (property_id) DO UPDATE SET kind = excluded.kind,
              headline = excluded.headline, body = excluded.body, location = excluded.location,
              lot_hidden_by_client = excluded.lot_hidden_by_client, usage = excluded.usage,
              registry_note = excluded.registry_note, floor = excluded.floor,
              floor_band = excluded.floor_band, total_floors = excluded.total_floors,
              approval_kind = excluded.approval_kind, approval_date = excluded.approval_date,
              direction = excluded.direction, direction_basis = excluded.direction_basis,
              rooms = excluded.rooms, bathrooms = excluded.bathrooms,
              immediate_move_in = excluded.immediate_move_in,
              parking_total = excluded.parking_total,
              parking_per_household = excluded.parking_per_household,
              maintenance_type = excluded.maintenance_type,
              maintenance_items = excluded.maintenance_items,
              maintenance_unverified = excluded.maintenance_unverified,
              updated_by_membership_id = excluded.updated_by_membership_id,
              updated_at = excluded.updated_at, version = a.version + 1
            """)
        .params(params)
        .update();
  }

  private static String name(Enum<?> value) {
    return value == null ? null : value.name();
  }
}
