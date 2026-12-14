-- What the ticket mail prints about a show, as Catalog named it when the booking was made. Nullable: older bookings
-- and older application versions leave them empty, and the mail then goes out without them.
ALTER TABLE booking ADD COLUMN movie_title text, ADD COLUMN venue_name text, ADD COLUMN screen_name text;
