package be.enrosed.finance.banking;

import be.enrosed.shared.security.AdminIdentityProvider;
import be.enrosed.finance.odoo.OdooPurchaseImportService;
import be.enrosed.finance.odoo.OdooCostImportStore;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import java.util.List;

@Path("/api/bank-statements") @Produces(MediaType.APPLICATION_JSON) @Consumes(MediaType.APPLICATION_JSON)
@RolesAllowed(AdminIdentityProvider.ADMIN_ROLE)
public class BankStatementResource {
    @Inject BankStatementService service;
    @Inject OdooPurchaseImportService incomingDocuments;
    @Inject BankCostRegistrationService costRegistration;
    @Inject BankLineClassificationService classifications;
    @Inject BankLineUnlinkService unlinks;
    /** {@code from} (YYYY-MM-DD): the lines from that day on plus every older line still to link; without it every line. */
    @be.enrosed.shared.http.ListETag
    @GET public List<BankStatementLineEntity> list(@QueryParam("from") String from){return service.list(from);}
    /** "Boeken als": an internal transfer, cancellation pair, VAT, a loan, capital, private money or something else. */
    @POST @Path("/{id}/classification") public BankLineClassificationService.Result classify(@PathParam("id") long id,BankLineClassificationService.Request request){return classifications.classify(id,request);}
    @DELETE @Path("/{id}/classification") public void unclassify(@PathParam("id") long id){classifications.unclassify(id);}
    @POST public BankStatementLineEntity create(BankStatementService.ManualRequest request){return service.create(request);}
    @GET @Path("/{id}/suggestions") public List<BankStatementService.Match> suggestions(@PathParam("id") long id){return service.suggestions(id);}
    @POST @Path("/{id}/allocation") public BankStatementLineEntity allocate(@PathParam("id") long id,BankStatementService.Allocation request){return service.allocate(id,request);}
    @DELETE @Path("/{id}/allocation") public void unallocate(@PathParam("id") long id){service.unallocate(id);}
    @POST @Path("/{id}/links") public BankStatementLineEntity link(@PathParam("id") long id,BankStatementService.OutgoingLinks request){return service.linkExisting(id,request);}
    @DELETE @Path("/{id}/links") public void unlink(@PathParam("id") long id){service.unlinkExisting(id);}
    /** What "Transactie losmaken" does before it does it; {@code keepParts}: a part of a payment in parts stays on it, open. */
    @GET @Path("/{id}/unlink-plan") public BankLineUnlinkService.Plan unlinkPlan(@PathParam("id") long id,@QueryParam("keepParts") @DefaultValue("false") boolean keepParts){return unlinks.plan(id,keepParts);}
    /** The plan, done: the line comes off everything it carries and nothing stays half linked. */
    @POST @Path("/{id}/unlink") public BankLineUnlinkService.Plan unlinkAll(@PathParam("id") long id,BankLineUnlinkService.Request request){return unlinks.unlink(id,request);}
    @POST @Path("/{id}/cost-payment") public BankStatementLineEntity costPayment(@PathParam("id") long id,BankStatementService.CostAllocation request){return service.recordCostPayment(id,request);}
    @POST @Path("/{id}/cost-registration")
    public BankCostRegistrationService.Result registerCost(@PathParam("id") long id,BankCostRegistrationService.Request request) {
        try {return costRegistration.register(id,request);}
        catch(BankCostRegistrationService.Conflict conflict) {throw conflict;}
        catch(be.enrosed.shared.BusinessRuleException invalid) {throw new be.enrosed.shared.UnprocessableBusinessRuleException(invalid.getMessage());}
    }
    @DELETE @Path("/{id}") public void delete(@PathParam("id") long id){service.delete(id);}

    @GET @Path("/{id}/odoo-purchase-invoices")
    public OdooPurchaseImportService.Page incomingDocuments(@PathParam("id") long id,@QueryParam("afterId") @DefaultValue("0") long afterId,@QueryParam("limit") @DefaultValue("50") int limit) {return incomingDocuments.list(id,afterId,limit);}
    @GET @Path("/{id}/odoo-purchase-invoices/{documentId}/preview")
    public OdooPurchaseImportService.Preview incomingPreview(@PathParam("id") long id,@PathParam("documentId") long documentId,@QueryParam("existingCompanyCostId") Long costId) {return incomingDocuments.preview(id,documentId,costId);}
    @POST @Path("/{id}/odoo-purchase-invoice")
    public OdooCostImportStore.Result registerIncoming(@PathParam("id") long id,OdooPurchaseImportService.Request request) {return incomingDocuments.register(id,request);}

    @jakarta.ws.rs.ext.Provider
    public static class CostRegistrationConflictMapper implements jakarta.ws.rs.ext.ExceptionMapper<BankCostRegistrationService.Conflict> {
        @Override public jakarta.ws.rs.core.Response toResponse(BankCostRegistrationService.Conflict failure) {
            return jakarta.ws.rs.core.Response.status(409).type(MediaType.APPLICATION_JSON).header("Cache-Control","no-store")
                    .entity(java.util.Map.of("status",409,"code",failure.code,"message",failure.getMessage())).build();
        }
    }
}
