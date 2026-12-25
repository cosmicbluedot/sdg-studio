package dev.sdg.core.generator;

import net.datafaker.Faker;

import java.util.List;
import java.util.Locale;
import java.util.random.RandomGenerator;

/**
 * Curated registry of fast, zero-reflection Datafaker 3.x and enterprise regulatory ID providers
 * used by {@link ColumnValueGenerator} and advertised via {@code /api/metadata}.
 *
 * <p>All built-in presets dispatch directly to Datafaker's typed providers (or deterministic
 * {@link RegulatoryIdGenerator} algorithms) rather than reflection-based {@code faker.expression}
 * lookups. Unrecognized provider strings still fall back to {@code faker.expression("#{" + provider + "}")}
 * so advanced Datafaker expressions remain supported.
 */
public final class FakerProviderRegistry {

    private static final List<String> PRESET_IDS = List.of(
            // People & Identity
            "name.firstName",
            "name.lastName",
            "name.fullName",
            "name.prefix",
            "name.suffix",
            "name.title",
            "name.username",
            "job.title",
            "job.field",
            "job.seniority",
            "job.position",
            // Contact & Internet
            "internet.emailAddress",
            "internet.safeEmailAddress",
            "internet.domainName",
            "internet.url",
            "internet.ipV4Address",
            "internet.ipV6Address",
            "internet.macAddress",
            "internet.userAgent",
            "internet.slug",
            "phone.phoneNumber",
            "phone.cellPhone",
            // Address & Geography
            "address.streetAddress",
            "address.secondaryAddress",
            "address.city",
            "address.state",
            "address.stateAbbr",
            "address.zipCode",
            "address.country",
            "address.countryCode",
            "address.latitude",
            "address.longitude",
            "address.timeZone",
            "address.fullAddress",
            // Company & Commerce
            "company.name",
            "company.industry",
            "company.profession",
            "company.bs",
            "company.buzzword",
            "company.url",
            "commerce.productName",
            "commerce.department",
            "commerce.material",
            "commerce.brand",
            "commerce.price",
            "commerce.promotionCode",
            "barcode.ean13",
            "barcode.ean8",
            // Finance & Banking
            "finance.validIban",
            "finance.iban",
            "finance.bic",
            "finance.luhnCard",
            "finance.creditCard",
            "finance.routingNumber",
            "finance.cusip",
            "finance.isin",
            "currency.code",
            "currency.name",
            "stock.nsdqSymbol",
            "stock.nyseSymbol",
            // Healthcare & Life Sciences
            "healthcare.npi",
            "medical.diseaseName",
            "medical.medicineName",
            "medical.hospitalName",
            "medical.symptoms",
            // Government, Regulatory & Automotive IDs
            "id.validSsn",
            "id.testSsn",
            "id.testEin",
            "idNumber.valid",
            "passport.valid",
            "auto.vin",
            "vehicle.make",
            "vehicle.model",
            "vehicle.licensePlate",
            // Tech, Cloud & DevOps
            "app.name",
            "app.version",
            "aws.region",
            "aws.service",
            "device.modelName",
            "device.platform",
            "device.manufacturer",
            "crypto.sha256",
            "crypto.md5",
            "file.fileName",
            "file.mimeType",
            "programmingLanguage.name",
            // Text, Books & Colors
            "lorem.word",
            "lorem.words",
            "lorem.sentence",
            "lorem.paragraph",
            "book.title",
            "color.name",
            "color.hex",
            // Logistics & Aviation
            "aviation.airport",
            "aviation.airline",
            "aviation.flight",
            "nation.isoCountry",
            "nation.isoLanguage"
    );

    private FakerProviderRegistry() {}

    /** Returns the canonical, immutable list of built-in Faker and regulatory preset identifiers. */
    public static List<String> allPresetIds() {
        return PRESET_IDS;
    }

    /** Generates a deterministic string value for the requested provider key. */
    public static String generate(String rawProvider, Faker faker, RandomGenerator rng) {
        String provider = (rawProvider != null && !rawProvider.isBlank()) ? rawProvider.trim() : "lorem.word";
        return switch (provider.toLowerCase(Locale.ROOT)) {
            // People & Identity
            case "name.firstname", "person.firstname" -> faker.name().firstName();
            case "name.lastname", "person.lastname" -> faker.name().lastName();
            case "name.fullname", "person.fullname" -> faker.name().fullName();
            case "name.prefix" -> faker.name().prefix();
            case "name.suffix" -> faker.name().suffix();
            case "name.title" -> faker.name().title();
            case "name.username", "internet.username" -> faker.credentials().username();
            case "job.title" -> faker.job().title();
            case "job.field" -> faker.job().field();
            case "job.seniority" -> faker.job().seniority();
            case "job.position" -> faker.job().position();

            // Contact & Internet
            case "internet.emailaddress", "internet.email" -> faker.internet().emailAddress();
            case "internet.safeemailaddress" -> faker.internet().safeEmailAddress();
            case "internet.domainname" -> faker.internet().domainName();
            case "internet.url" -> faker.internet().url();
            case "internet.ipv4address" -> faker.internet().ipV4Address();
            case "internet.ipv6address" -> faker.internet().ipV6Address();
            case "internet.macaddress" -> faker.internet().macAddress();
            case "internet.useragent" -> faker.internet().userAgent();
            case "internet.slug" -> faker.internet().slug();
            case "phone.phonenumber", "phonenumber.phonenumber" -> faker.phoneNumber().phoneNumber();
            case "phone.cellphone", "phonenumber.cellphone" -> faker.phoneNumber().cellPhone();

            // Address & Geography
            case "address.streetaddress" -> faker.address().streetAddress();
            case "address.secondaryaddress" -> faker.address().secondaryAddress();
            case "address.city" -> faker.address().city();
            case "address.state" -> faker.address().state();
            case "address.stateabbr" -> faker.address().stateAbbr();
            case "address.zipcode" -> faker.address().zipCode();
            case "address.country" -> faker.address().country();
            case "address.countrycode" -> faker.address().countryCode();
            case "address.latitude" -> faker.address().latitude();
            case "address.longitude" -> faker.address().longitude();
            case "address.timezone" -> faker.address().timeZone();
            case "address.fulladdress" -> faker.address().fullAddress();

            // Company & Commerce
            case "company.name" -> faker.company().name();
            case "company.industry" -> faker.company().industry();
            case "company.profession" -> faker.company().profession();
            case "company.bs" -> faker.company().bs();
            case "company.buzzword" -> faker.company().buzzword();
            case "company.url" -> faker.company().url();
            case "commerce.productname" -> faker.commerce().productName();
            case "commerce.department" -> faker.commerce().department();
            case "commerce.material" -> faker.commerce().material();
            case "commerce.brand" -> faker.commerce().brand();
            case "commerce.price" -> faker.commerce().price();
            case "commerce.promotioncode" -> faker.commerce().promotionCode();
            case "barcode.ean13" -> String.valueOf(faker.barcode().ean13());
            case "barcode.ean8" -> String.valueOf(faker.barcode().ean8());

            // Finance & Banking
            case "finance.iban" -> faker.finance().iban();
            case "finance.validiban" -> RegulatoryIdGenerator.generateValidIban(rng);
            case "finance.bic" -> faker.finance().bic();
            case "finance.luhncard" -> RegulatoryIdGenerator.generateLuhnTestCard(rng);
            case "finance.creditcard" -> faker.finance().creditCard();
            case "finance.routingnumber" -> RegulatoryIdGenerator.generateAbaRoutingNumber(rng);
            case "finance.cusip" -> RegulatoryIdGenerator.generateCusip(rng);
            case "finance.isin" -> RegulatoryIdGenerator.generateIsin(rng);
            case "currency.code", "money.currencycode" -> faker.money().currencyCode();
            case "currency.name", "money.currency" -> faker.money().currency();
            case "stock.nsdqsymbol" -> faker.stock().nsdqSymbol();
            case "stock.nysesymbol" -> faker.stock().nyseSymbol();

            // Healthcare & Life Sciences
            case "healthcare.npi" -> RegulatoryIdGenerator.generateNpi(rng);
            case "medical.diseasename", "medical.medicinename", "medical.hospitalname", "medical.symptoms" ->
                    generateMedical(provider.toLowerCase(Locale.ROOT), faker);

            // Government, Regulatory & Automotive IDs
            case "id.validssn" -> RegulatoryIdGenerator.generateValidSsn(rng);
            case "id.testssn" -> String.format("9%02d-%02d-%04d", rng.nextInt(100), rng.nextInt(1, 99), rng.nextInt(1, 9999));
            case "id.testein" -> String.format("99-%07d", rng.nextInt(1_000_000, 9_999_999));
            case "idnumber.valid" -> faker.idNumber().valid();
            case "passport.valid" -> faker.passport().valid();
            case "auto.vin" -> RegulatoryIdGenerator.generateVin(rng);
            case "vehicle.make" -> faker.vehicle().make();
            case "vehicle.model" -> faker.vehicle().model();
            case "vehicle.licenseplate" -> faker.vehicle().licensePlate();

            // Tech, Cloud & DevOps
            case "app.name" -> faker.app().name();
            case "app.version" -> faker.app().version();
            case "aws.region" -> faker.aws().region();
            case "aws.service" -> faker.aws().service();
            case "device.modelname" -> faker.device().modelName();
            case "device.platform" -> faker.device().platform();
            case "device.manufacturer" -> faker.device().manufacturer();
            case "crypto.sha256", "hashing.sha256" -> faker.hashing().sha256();
            case "crypto.md5", "hashing.md5" -> faker.hashing().md5();
            case "file.filename" -> faker.file().fileName();
            case "file.mimetype" -> faker.file().mimeType();
            case "programminglanguage.name" -> faker.programmingLanguage().name();

            // Text, Books & Colors
            case "lorem.word" -> faker.lorem().word();
            case "lorem.words" -> String.join(" ", faker.lorem().words(3));
            case "lorem.sentence" -> faker.lorem().sentence(6);
            case "lorem.paragraph" -> faker.lorem().paragraph(2);
            case "book.title" -> faker.book().title();
            case "color.name" -> faker.color().name();
            case "color.hex" -> faker.color().hex();

            // Logistics & Aviation
            case "aviation.airport" -> faker.aviation().airport();
            case "aviation.airline" -> faker.aviation().airline();
            case "aviation.flight" -> faker.aviation().flight();
            case "nation.isocountry" -> faker.nation().isoCountry();
            case "nation.isolanguage" -> faker.nation().isoLanguage();

            default -> faker.expression("#{" + provider + "}");
        };
    }

    @SuppressWarnings("removal")
    private static String generateMedical(String key, Faker faker) {
        return switch (key) {
            case "medical.diseasename" -> faker.medical().diseaseName();
            case "medical.medicinename" -> faker.medical().medicineName();
            case "medical.hospitalname" -> faker.medical().hospitalName();
            default -> faker.medical().symptoms();
        };
    }
}
