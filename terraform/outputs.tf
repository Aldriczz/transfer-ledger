# What the Helm chart needs to know.
output "cluster_name" {
  value = aws_eks_cluster.main.name
}

output "database_urls" {
  description = "services.*.database"
  value = {
    ledger-api        = "jdbc:postgresql://${aws_db_instance.main.endpoint}/ledger?sslmode=require"
    statement-service = "jdbc:postgresql://${aws_db_instance.main.endpoint}/statements?sslmode=require"
  }
}

output "database_administrator_secret" {
  description = "Where AWS keeps the password for running db/setup.sql once"
  value       = aws_db_instance.main.master_user_secret[0].secret_arn
}

output "redis_address" {
  description = "For the secret redis-url: rediss://:PASSWORD@ADDRESS:6379"
  value       = aws_elasticache_replication_group.main.primary_endpoint_address
}

output "data_networks" {
  description = "networkPolicy.targets.database.to and redis.to, as ipBlock"
  value       = aws_subnet.data[*].cidr_block
}
