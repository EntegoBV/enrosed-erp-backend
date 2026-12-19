-- The exact file accepted by Brevo or SMTP. Gmail files remain on Gmail.
alter table inbox_attachment add column if not exists erp_content bytea;
