package be.enrosed.sales.adapter.in.rest;

import be.enrosed.sales.application.IncomingPaymentService;
import be.enrosed.sales.application.PartnerAdvanceScheduleService;
import be.enrosed.sales.application.PartnerFinancingService;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import java.time.LocalDate;
import java.util.List;

@Path("/api") @Produces(MediaType.APPLICATION_JSON) @RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
public class PartnerFinanceResource {
    @Inject IncomingPaymentService incoming;
    @Inject PartnerFinancingService partner;
    @Inject PartnerAdvanceScheduleService schedules;
    @Inject be.enrosed.sales.application.SalesOrderService sales;
    @Inject be.enrosed.sales.application.PartnerAdvanceContents contents;
    @Inject be.enrosed.sales.application.PartnerContainerDeletionService deletion;

    @GET @Path("/purchase-orders/{id}/partner-container-deletion")
    public be.enrosed.sales.application.PartnerContainerDeletionService.Preview deletionPreview(@PathParam("id") long id) {
        return deletion.preview(id);
    }
    @POST @Path("/purchase-orders/{id}/partner-container-deletion") @Consumes(MediaType.APPLICATION_JSON)
    public be.enrosed.sales.application.PartnerContainerDeletionService.Deleted deleteContainer(@PathParam("id") long id,
            be.enrosed.sales.application.PartnerContainerDeletionService.Request request) {
        return deletion.delete(id, request);
    }
    @be.enrosed.shared.http.ListETag
    @GET @Path("/incoming-payments")
    public List<IncomingPaymentService.IncomingPayment> incoming(@QueryParam("from") String from) {
        try { return incoming.list(from == null || from.isBlank() ? null : LocalDate.parse(from)); }
        catch (java.time.format.DateTimeParseException invalid) { throw new BusinessRuleException("Begindatum moet JJJJ-MM-DD zijn"); }
    }
    @be.enrosed.shared.http.ListETag
    @GET @Path("/partner-financing")
    public List<PartnerFinancingService.Summary> list() { return partner.list(); }
    @GET @Path("/purchase-orders/{id}/partner-financing")
    public PartnerFinancingService.Summary get(@PathParam("id") long id) { return partner.get(id); }

    @GET @Path("/purchase-orders/{id}/partner-advance-schedule")
    public PartnerAdvanceScheduleService.Schedule schedule(@PathParam("id") long id) {
        return schedules.forEditor(id);
    }
    @PUT @Path("/purchase-orders/{id}/partner-advance-schedule") @Consumes(MediaType.APPLICATION_JSON)
    public PartnerAdvanceScheduleService.Schedule saveSchedule(@PathParam("id") long id,
            PartnerAdvanceScheduleService.Request request) { return schedules.save(id, request); }

    @POST @Path("/purchase-orders/{id}/partner-advance-schedule/apply-current-costs") @Consumes(MediaType.APPLICATION_JSON)
    public PartnerAdvanceScheduleService.Schedule applyCurrentCosts(@PathParam("id") long id,
            PartnerAdvanceScheduleService.CostConfirmation confirmation) {
        return schedules.applyCurrentCosts(id, confirmation);
    }

    @POST @Path("/purchase-orders/{id}/partner-advance-schedule/{rowId}/invoice")
    public SalesOrderResource.OrderView scheduleInvoice(@PathParam("id") long id, @PathParam("rowId") long rowId) {
        var invoice = schedules.createInvoice(id, rowId);
        var priced = sales.price(invoice);
        return new SalesOrderResource.OrderView(invoice, priced, false, null, null, null, null,
                incoming.summary(invoice, priced), partner.accounting(invoice, priced), null, null,
                contents.find(invoice).orElse(null)).withContainer(sales.containerNames(List.of(id)).get(id));
    }
    /** How much the advances over-financed a container that arrived short; read-only. */
    @GET @Path("/purchase-orders/{id}/partner-credit-proposal")
    public PartnerFinancingService.PartnerCreditProposal creditProposal(@PathParam("id") long id) { return partner.creditProposal(id); }
    @GET @Path("/purchase-orders/{id}/partner-settlement-availability")
    public be.enrosed.sales.application.PartnerSettlementLedger.Availability settlementAvailability(@PathParam("id") long id) {
        return sales.partnerSettlementAvailabilityWithReports(id);
    }
}
